package com.jellemax.detour.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.jellemax.detour.BuildConfig
import com.jellemax.detour.data.prefs
import com.jellemax.detour.drive.LeanLoggerCalibration
import com.jellemax.detour.drive.LeanLoggerLean
import com.jellemax.detour.drive.LeanLoggerMount
import com.jellemax.detour.drive.LeanLoggerStream
import com.jellemax.detour.presentation.LeanGaugeState
import com.jellemax.detour.presentation.LeanGaugeTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

private const val TAG = "LeanLogger"

/**
 * The one LeanLogger IMU connection: for the length of a lean-tracking trip it
 * turns the 100 Hz stream into live lean ([gauge], [freshLeanDeg]) and, when
 * [recordRaw] is on, also records it raw for offline lean estimation.
 *
 * Per recorded trip, keyed by the trip's `startTimeMs` like the rest of the trip data:
 * `files/leanlogger/<startTimeMs>.csv` (rows from the shared [LeanLoggerStream])
 * and `<startTimeMs>.json`, the sensor's info characteristic as read on the
 * last connect (firmware, scales, gyro bias). Outside `accounts/`, so never in
 * a cloud backup (backup_rules.xml): ~20 MB an hour of samples that describe
 * one sensor.
 *
 * Stays in app/: it is all Bluetooth GATT plumbing; the byte layout is shared.
 * GATT callbacks arrive on a binder thread while [start]/[stop] come from the
 * service, so every touch of the writer and the connection holds [lock].
 */
@SuppressLint("MissingPermission")  // start() returns early without hasPermission()
object LeanLoggerRecorder {
    private val SERVICE = UUID.fromString("99780001-f0ca-42ec-a898-f43a1dfdbf5b")
    private val SAMPLES = UUID.fromString("99780002-f0ca-42ec-a898-f43a1dfdbf5b")
    private val INFO = UUID.fromString("99780003-f0ca-42ec-a898-f43a1dfdbf5b")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** 13 samples a packet; the sensor falls back to 1 a packet at the default 23. */
    private const val MTU = 247
    private const val DIR = "leanlogger"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_RECORD_RAW = "recording"
    private const val KEY_MOUNT = "mount"
    private const val KEY_UPRIGHT_OFFSET = "upright_offset"
    /** The gauge needs ~10 Hz, not the stream's 100. */
    private const val PUBLISH_EVERY_MS = 100L
    /** How often info is re-read while the sensor has no gyro bias yet; it sets
     *  one after its first still 2 s and does not notify the change. */
    private const val INFO_REREAD_MS = 3_000L

    /** Its own bag, not [com.jellemax.detour.data.Settings]: that class is at
     *  detekt's LargeClass limit, and nothing but this recorder reads these.
     *  Opened lazily: [prefs] needs the platform initialised. */
    private val prefs by lazy { prefs("leanlogger") }

    /** Connect on lean-tracking trips. Until first set it inherits [recordRaw]'s
     *  value (that key was the only switch before live lean existed), persisted on
     *  first read so turning raw recording off later does not turn this off too. */
    var enabled: Boolean
        get() {
            // Prefs has no contains(): a key reads both defaults only when absent.
            val absent = prefs.bool(KEY_ENABLED, true) != prefs.bool(KEY_ENABLED, false)
            if (absent) prefs.put(KEY_ENABLED, recordRaw)
            return prefs.bool(KEY_ENABLED, false)
        }
        set(value) = prefs.put(KEY_ENABLED, value)

    /** Also write the raw stream to a per-trip CSV; read at [start]. */
    var recordRaw: Boolean
        get() = prefs.bool(KEY_RECORD_RAW, false)
        set(value) = prefs.put(KEY_RECORD_RAW, value)

    var mount: LeanLoggerMount
        get() = LeanLoggerMount.entries.firstOrNull { it.name == prefs.string(KEY_MOUNT) } ?: LeanLoggerMount.USB_REAR
        set(value) = synchronized(lock) {
            prefs.put(KEY_MOUNT, value.name)
            // Peaks measured with the old axis map are mirrored; they cannot carry over.
            tracker.reset()
            estimator = newEstimator()
        }

    /** The lean read with the bike upright on its wheels, subtracted from every reading. */
    var uprightOffsetDeg: Double
        get() = prefs.float(KEY_UPRIGHT_OFFSET, 0f).toDouble()
        set(value) = synchronized(lock) {
            prefs.put(KEY_UPRIGHT_OFFSET, value.toFloat())
            estimator = newEstimator()
        }

    private val lock = Any()
    private var app: Context? = null
    private var tripStartMs = 0L
    private var speedMps: () -> Double = { 0.0 }
    /** Between [start] and [stop]; [out] alone no longer says so, the CSV being optional. */
    private var running = false
    private var out: BufferedWriter? = null
    // Two streams: rows() and samples() share the clock-unwrap state, and the CSV
    // may stop (write error) while the live path goes on.
    private var csvStream = LeanLoggerStream()
    private var liveStream = LeanLoggerStream()
    private var calibration = LeanLoggerCalibration()
    private var estimator: LeanLoggerLean? = null
    private val tracker = LeanGaugeTracker()
    private var lastPublishMs = 0L
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    /** Notifications enabled on the current connection; a bias re-read must not re-subscribe. */
    private var subscribed = false

    private val _gauge = MutableStateFlow<LeanGaugeState?>(null)
    /** Live lean for the map gauge; null whenever no trip is connected. */
    val gauge: StateFlow<LeanGaugeState?> = _gauge.asStateFlow()

    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** Fires [LeanGaugeTracker.FRESH_MS] after the last packet, so the gauge shows `lost` when samples stop. */
    private val publishLost = Runnable {
        synchronized(lock) { if (running) _gauge.value = tracker.state(SystemClock.elapsedRealtime()) }
    }

    /** Re-reads info until the bias is valid; the answer comes back through [onInfo]. */
    private val rereadInfo: Runnable = Runnable {
        synchronized(lock) {
            // Not yet subscribed = a reconnect still setting up; its onInfo restarts this.
            val g = gatt?.takeIf { running && subscribed } ?: return@synchronized
            val info = g.getService(SERVICE)?.getCharacteristic(INFO)
            // false: another GATT op in flight; try again next round.
            if (info == null || !g.readCharacteristic(info)) main.postDelayed(rereadInfo, INFO_REREAD_MS)
        }
    }

    /** The current lean, or null without a sample in the last [LeanGaugeTracker.FRESH_MS]. */
    fun freshLeanDeg(): Double? = tracker.freshLeanDeg(SystemClock.elapsedRealtime())

    private fun newEstimator() = LeanLoggerLean(calibration, mount, uprightOffsetDeg)

    fun csvFile(context: Context, tripStartMs: Long) = File(File(context.filesDir, DIR), "$tripStartMs.csv")
    private fun infoFile(context: Context, tripStartMs: Long) = File(File(context.filesDir, DIR), "$tripStartMs.json")

    /** Runtime grants for scanning and connecting; below Android 12 the trip's
     *  own location grant covers the scan and BLUETOOTH/BLUETOOTH_ADMIN are install-time. */
    fun hasPermission(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Starts looking for the sensor. A no-op unless enabled in Settings and granted,
     *  or when already running ([speedMps] is read on the BLE thread, per packet).
     *  ponytail: Bluetooth off at trip start means no sensor for that trip; a
     *  BluetoothAdapter.ACTION_STATE_CHANGED receiver if that turns out to matter. */
    fun start(context: Context, tripStartMs: Long, speedMps: () -> Double): Unit = synchronized(lock) {
        if (running || !enabled || !hasPermission(context)) return
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        if (recordRaw) out = openCsv(context, tripStartMs)
        running = true
        app = context.applicationContext
        this.tripStartMs = tripStartMs
        this.speedMps = speedMps
        csvStream = LeanLoggerStream()
        liveStream = LeanLoggerStream()
        calibration = LeanLoggerCalibration()
        estimator = newEstimator()
        tracker.reset()
        lastPublishMs = 0L
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        scanning = true
    }

    private fun openCsv(context: Context, tripStartMs: Long): BufferedWriter? {
        val csv = csvFile(context, tripStartMs)
        return try {
            csv.parentFile?.mkdirs()
            // Appends: a trip that left Moto mode and came back resumes its own file.
            val fresh = csv.length() == 0L
            FileOutputStream(csv, true).bufferedWriter().apply {
                if (fresh) { write(LeanLoggerStream.CSV_HEADER); newLine() }
            }
        } catch (e: IOException) {
            // inline: a recording nobody asked to see live; live lean and the trip go on without it
            Log.w(TAG, "cannot open $csv", e)
            null
        }
    }

    /** Disconnects; [keep] false deletes [tripStartMs]'s recording, for a trip that
     *  was not saved. The deletion runs even when not connected: a trip that left
     *  Moto mode was disconnected earlier but may still have left a file. */
    fun stop(context: Context, keep: Boolean, tripStartMs: Long): Unit = synchronized(lock) {
        if (running) {
            running = false  // first: the disconnect callback below must not reconnect
            speedMps = { 0.0 }  // the lambda holds the service; this object outlives it
            stopScan(context)
            gatt?.close()
            gatt = null
            estimator = null
            tracker.reset()
            main.removeCallbacks(publishLost)
            main.removeCallbacks(rereadInfo)
            _gauge.value = null
            out?.let { runCatching { it.close() } }
            out = null
        }
        // A no-op when none was written; still catches a CSV a write error closed mid-trip.
        if (!keep) {
            csvFile(context, tripStartMs).delete()
            infoFile(context, tripStartMs).delete()
        }
    }

    /** A share of the trip's samples and info, or null when that trip has no recording. */
    fun shareIntent(context: Context, tripStartMs: Long): Intent? {
        val csv = csvFile(context, tripStartMs).takeIf { it.isFile } ?: return null
        val uris = listOf(csv, infoFile(context, tripStartMs)).filter { it.isFile }.map { uriFor(context, it) }
        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)

    private fun stopScan(context: Context) {
        if (!scanning) return
        scanning = false
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private fun connect(device: BluetoothDevice, autoConnect: Boolean) {
        val ctx = app ?: return
        gatt?.close()
        subscribed = false
        // autoConnect after a drop: the stack waits for the sensor to come back
        // in range with no scan of ours running.
        gatt = device.connectGatt(ctx, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult): Unit = synchronized(lock) {
            if (!running || gatt != null) return
            app?.let { stopScan(it) }
            connect(result.device, autoConnect = false)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int): Unit = synchronized(lock) {
            if (g != gatt) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> g.requestMtu(MTU)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    main.removeCallbacks(rereadInfo)
                    if (running) connect(g.device, autoConnect = true)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            g.getService(SERVICE)?.getCharacteristic(INFO)?.let { g.readCharacteristic(it) }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = onInfo(g, value)

        @Deprecated("Below API 33 only; the overload above replaces it")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) @Suppress("DEPRECATION") onInfo(g, c.value)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            onSamples(value)

        @Deprecated("Below API 33 only; the overload above replaces it")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) @Suppress("DEPRECATION") onSamples(c.value)
        }
    }

    /** Info read, so the stream can start: calibrate from it (and save it beside a
     *  recording), then subscribe to samples. Without a valid bias yet, schedules a
     *  re-read; live lean waits for it (see [onSamples]), the CSV does not. */
    private fun onInfo(g: BluetoothGatt, value: ByteArray?): Unit = synchronized(lock) {
        val ctx = app ?: return
        if (!running || g != gatt) return
        // Empty = a failed read (API 33+); keep the calibration and file we have.
        value?.takeIf { it.isNotEmpty() }?.let {
            calibration = LeanLoggerCalibration.fromInfoJson(it.decodeToString())
            if (out != null) runCatching { infoFile(ctx, tripStartMs).writeBytes(it) }
        }
        // Also after a reconnect: a fresh filter, not one that integrated across the gap.
        estimator = newEstimator()
        main.removeCallbacks(rereadInfo)
        if (!calibration.biasValid) main.postDelayed(rereadInfo, INFO_REREAD_MS)
        if (subscribed) return
        val samples = g.getService(SERVICE)?.getCharacteristic(SAMPLES) ?: return
        val cccd = samples.getDescriptor(CCCD) ?: return
        g.setCharacteristicNotification(samples, true)
        subscribed = true
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, enable)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = enable
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun onSamples(value: ByteArray?): Unit = synchronized(lock) {
        if (!running || value == null) return
        out?.let { record(it, value) }
        // Unbiased, the gyro's raw offset reads as ~20 degrees of constant lean:
        // no tracker sample, so freshLeanDeg() stays null and the phone's lean is used.
        val lean = estimator?.takeIf { calibration.biasValid } ?: return
        val speed = speedMps()
        val now = SystemClock.elapsedRealtime()
        for (s in liveStream.samples(value)) tracker.onSample(lean.update(s, speed), speed, now)
        if (now - lastPublishMs >= PUBLISH_EVERY_MS) {
            lastPublishMs = now
            _gauge.value = tracker.state(now)
        }
        // Re-armed per packet, not per publish: from a publish up to 100 ms before
        // the last sample it would fire while that sample is still fresh, and never again.
        main.removeCallbacks(publishLost)
        main.postDelayed(publishLost, LeanGaugeTracker.FRESH_MS)
    }

    private fun record(writer: BufferedWriter, value: ByteArray) {
        try {
            // Buffered: ~130 rows per flush at 100 Hz, so the binder thread rarely touches disk.
            for (row in csvStream.rows(value, System.currentTimeMillis())) { writer.write(row); writer.newLine() }
        } catch (e: IOException) {
            // inline: the recording is a side product; live lean goes on without it
            Log.w(TAG, "write failed; recording stops", e)
            out = null
            runCatching { writer.close() }
        }
    }
}

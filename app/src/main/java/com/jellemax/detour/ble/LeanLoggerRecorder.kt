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
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.jellemax.detour.BuildConfig
import com.jellemax.detour.data.prefs
import com.jellemax.detour.drive.LeanLoggerStream
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.util.UUID

private const val TAG = "LeanLogger"

/**
 * Records a LeanLogger IMU sensor's raw 100 Hz stream for the length of a trip,
 * for offline lean estimation. Nothing is shown live; the file is the product.
 *
 * Per trip, keyed by the trip's `startTimeMs` like the rest of the trip data:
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

    private const val KEY_ENABLED = "recording"

    /** Its own bag, not [com.jellemax.detour.data.Settings]: that class is at
     *  detekt's LargeClass limit, and nothing but this recorder reads the switch.
     *  Opened lazily: [prefs] needs the platform initialised. */
    private val prefs by lazy { prefs("leanlogger") }
    var enabled: Boolean
        get() = prefs.bool(KEY_ENABLED, false)
        set(value) = prefs.put(KEY_ENABLED, value)

    private val lock = Any()
    private var app: Context? = null
    private var tripStartMs = 0L
    private var out: BufferedWriter? = null
    private var stream = LeanLoggerStream()
    private var gatt: BluetoothGatt? = null
    private var scanning = false

    fun csvFile(context: Context, tripStartMs: Long) = File(File(context.filesDir, DIR), "$tripStartMs.csv")
    private fun infoFile(context: Context, tripStartMs: Long) = File(File(context.filesDir, DIR), "$tripStartMs.json")

    /** Runtime grants for scanning and connecting; below Android 12 the trip's
     *  own location grant covers the scan and BLUETOOTH/BLUETOOTH_ADMIN are install-time. */
    fun hasPermission(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Starts looking for the sensor. A no-op unless enabled in Settings and granted.
     *  ponytail: Bluetooth off at trip start means no recording for that trip; a
     *  BluetoothAdapter.ACTION_STATE_CHANGED receiver if that turns out to matter. */
    fun start(context: Context, tripStartMs: Long): Unit = synchronized(lock) {
        if (out != null || !enabled || !hasPermission(context)) return
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        val csv = csvFile(context, tripStartMs)
        try {
            csv.parentFile?.mkdirs()
            out = csv.bufferedWriter().apply { write(LeanLoggerStream.CSV_HEADER); newLine() }
        } catch (e: IOException) {
            // inline: a recording nobody asked to see live; the trip itself must not fail over it
            Log.w(TAG, "cannot open $csv", e)
            return
        }
        app = context.applicationContext
        this.tripStartMs = tripStartMs
        stream = LeanLoggerStream()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        scanning = true
    }

    /** Ends the recording; [keep] false deletes it, for a trip that was not saved. */
    fun stop(context: Context, keep: Boolean): Unit = synchronized(lock) {
        val writer = out ?: return
        out = null  // first: the disconnect callback below must not reconnect
        stopScan(context)
        gatt?.close()
        gatt = null
        runCatching { writer.close() }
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
        // autoConnect after a drop: the stack waits for the sensor to come back
        // in range with no scan of ours running.
        gatt = device.connectGatt(ctx, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult): Unit = synchronized(lock) {
            if (out == null || gatt != null) return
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
                BluetoothProfile.STATE_DISCONNECTED -> if (out != null) connect(g.device, autoConnect = true)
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

    /** Info read, so the stream can start: save it, then subscribe to samples. */
    private fun onInfo(g: BluetoothGatt, value: ByteArray?): Unit = synchronized(lock) {
        val ctx = app ?: return
        if (out == null) return
        value?.let { runCatching { infoFile(ctx, tripStartMs).writeBytes(it) } }
        val samples = g.getService(SERVICE)?.getCharacteristic(SAMPLES) ?: return
        val cccd = samples.getDescriptor(CCCD) ?: return
        g.setCharacteristicNotification(samples, true)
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
        val writer = out ?: return
        if (value == null) return
        try {
            // Buffered: ~130 rows per flush at 100 Hz, so the binder thread rarely touches disk.
            for (row in stream.rows(value, System.currentTimeMillis())) { writer.write(row); writer.newLine() }
        } catch (e: IOException) {
            Log.w(TAG, "write failed; recording stops", e)
            app?.let { stop(it, keep = true) }
        }
    }
}

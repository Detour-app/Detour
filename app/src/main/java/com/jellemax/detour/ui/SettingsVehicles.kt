package com.jellemax.detour.ui

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.ble.LeanLoggerRecorder
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.drive.LeanLoggerMount
import com.jellemax.detour.presentation.formatFixed
import com.jellemax.detour.tracking.TripTrackingService
import kotlin.math.atan2
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Map paired Bluetooth (Classic) devices to a vehicle. When one connects, the
 * tracking service logs the trip under that vehicle — a Cardo for the moto,
 * the car's infotainment for driving. No scanning, so it needs
 * BLUETOOTH_CONNECT but never location.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VehicleSection() {
    val context = LocalContext.current
    val mapping by Settings.vehicleDevices.collectAsStateWithLifecycle()
    var hasPerm by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPerm = granted
        if (granted) TripTrackingService.refresh(context)
    }
    val bonded = remember(hasPerm) {
        if (!hasPerm) emptyList()
        else try {
            context.getSystemService(BluetoothManager::class.java)?.adapter
                ?.bondedDevices
                ?.sortedBy { runCatching { it.name }.getOrNull() ?: it.address }
                ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    // Which mode's "add device" picker is open, if any.
    var addTarget by remember { mutableStateOf<TravelMode?>(null) }
    // Which device's removal is waiting to be confirmed, by address.
    var removing by remember { mutableStateOf<String?>(null) }
    // Which vehicle's rename dialog is open, by address.
    var renaming by remember { mutableStateOf<String?>(null) }
    // A device picked from the "add" list, waiting for the rider to name it, by address.
    var naming by remember { mutableStateOf<String?>(null) }

    SettingsSection(stringResource(R.string.settings_vehicles)) {
        Text(
            stringResource(R.string.settings_vehicles_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasPerm) {
            Text(
                stringResource(R.string.settings_vehicles_grant),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = {
                permLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }) { Text(stringResource(R.string.settings_allow_bluetooth)) }
            return@SettingsSection
        }
        TravelMode.entries.forEach { mode ->
            val devices = mapping.values.filter { it.mode == mode }.sortedBy { it.displayName }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(mode.label, style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold)
                TextButton(onClick = { addTarget = mode }) {
                    Icon(Icons.Outlined.Add, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.settings_add_device))
                }
            }
            if (devices.isEmpty()) {
                Text(stringResource(R.string.settings_no_devices), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                devices.forEach { d ->
                    // The Bluetooth device's own name: for a pre-label entry
                    // migrated from the old format the address was stored as the
                    // name, so resolve the real one from the paired list. Shown
                    // as the sub-line whenever the rider has set a custom name.
                    val deviceName = if (d.name != d.address) d.name
                        else bonded.firstOrNull { it.address == d.address }
                            ?.let { runCatching { it.name }.getOrNull() } ?: d.address
                    val display = d.label?.takeIf { it.isNotBlank() } ?: deviceName
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { renaming = d.address },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(display, style = MaterialTheme.typography.bodyMedium)
                            if (d.label != null) {
                                Text(deviceName, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = { renaming = d.address }) {
                            Icon(
                                Icons.Outlined.Edit,
                                contentDescription = stringResource(R.string.settings_rename_named, display),
                                Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = { removing = d.address }) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.settings_remove_named, display),
                                Modifier.size(18.dp),
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.settings_share_vehicle_name, display),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Switch(
                            checked = d.shareName,
                            onCheckedChange = { Settings.setVehicleShareName(d.address, it) },
                        )
                    }
                    if (removing == d.address) {
                        ConfirmDialog(
                            title = stringResource(R.string.settings_remove_vehicle_title, display),
                            text = stringResource(R.string.settings_remove_vehicle_text, mode.label),
                            confirmLabel = stringResource(R.string.settings_remove),
                            onConfirm = {
                                Settings.removeVehicleDevice(d.address)
                                TripTrackingService.refresh(context)
                            },
                            onDismiss = { removing = null },
                        )
                    }
                    if (renaming == d.address) {
                        VehicleNameDialog(
                            title = stringResource(R.string.settings_rename_vehicle),
                            initial = display,
                            confirmLabel = stringResource(R.string.settings_save),
                            onConfirm = {
                                // Equal to the device name = no custom name; store
                                // blank so the entry falls back and the sub-line hides.
                                Settings.setVehicleLabel(
                                    d.address,
                                    it.takeIf { s -> s.trim() != deviceName } ?: "",
                                )
                                renaming = null
                            },
                            onDismiss = { renaming = null },
                        )
                    }
                }
            }
        }
    }

    addTarget?.let { mode ->
        val pending = naming
        if (pending != null) {
            val deviceName = bonded.firstOrNull { it.address == pending }
                ?.let { runCatching { it.name }.getOrNull() } ?: pending
            VehicleNameDialog(
                title = stringResource(R.string.settings_name_vehicle, mode.label),
                initial = deviceName,
                confirmLabel = stringResource(R.string.settings_add),
                onConfirm = {
                    Settings.addVehicleDevice(
                        pending, deviceName, mode,
                        label = it.takeIf { s -> s.trim() != deviceName },
                    )
                    TripTrackingService.refresh(context)
                    naming = null
                    addTarget = null
                },
                onDismiss = { naming = null },
            )
        } else {
            val unassigned = bonded.filter { !mapping.containsKey(it.address) }
            AlertDialog(
                onDismissRequest = { addTarget = null },
                title = { Text(stringResource(R.string.settings_add_vehicle_device, mode.label)) },
                text = {
                    if (unassigned.isEmpty()) {
                        Text(stringResource(R.string.settings_no_unassigned))
                    } else {
                        Column {
                            unassigned.forEach { device ->
                                val address = device.address
                                val name = runCatching { device.name }.getOrNull() ?: address
                                Text(
                                    name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { naming = address }
                                        .padding(vertical = 12.dp),
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { addTarget = null }) { Text(stringResource(R.string.settings_close)) }
                },
            )
        }
    }
}

/** A single-field dialog for naming or renaming a vehicle. Blank is allowed
 *  and clears the name back to the Bluetooth device's own; the field is capped
 *  at [Settings.VEHICLE_LABEL_MAX]. */
@Composable
private fun VehicleNameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= Settings.VEHICLE_LABEL_MAX) name = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.settings_vehicle_name_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
}

/**
 * Opt-in for [LeanLoggerRecorder]: a separate IMU board streamed to a file per
 * trip. The switch is the opt-in for scanning too, so the Bluetooth grants are
 * asked for here rather than at trip start, where no one is looking.
 */
@Composable
internal fun LeanLoggerSection() {
    val context = LocalContext.current
    // Only this switch writes the flag, so plain state mirrors it.
    var enabled by remember { mutableStateOf(LeanLoggerRecorder.enabled) }
    fun set(value: Boolean) { LeanLoggerRecorder.enabled = value; enabled = value }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results -> if (results.values.all { it }) set(true) }

    var recordRaw by remember { mutableStateOf(LeanLoggerRecorder.recordRaw) }
    var mount by remember { mutableStateOf(LeanLoggerRecorder.mount) }
    val messages = LocalAppMessages.current
    var settingUpright by remember { mutableStateOf(false) }
    // Prefs-backed, so poll while visible and on: the sensor comes and goes with the trip.
    var hasReading by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        hasReading = false
        while (enabled) {
            hasReading = LeanLoggerRecorder.freshLeanDeg() != null
            delay(500)
        }
    }
    if (settingUpright) {
        LaunchedEffect(Unit) {
            // The live reading already has the old offset subtracted, so add the mean to it.
            val samples = mutableListOf<Double>()
            repeat(40) {
                LeanLoggerRecorder.freshLeanDeg()?.let { samples += it }
                delay(50) // cancelled when leaving Settings (#897)
            }
            if (samples.isNotEmpty()) {
                val offset = LeanLoggerRecorder.uprightOffsetDeg + samples.average()
                LeanLoggerRecorder.uprightOffsetDeg = offset
                messages.showNotice(
                    context.getString(
                        R.string.settings_calibrated,
                        formatFixed(offset, 1, Settings.decimalSeparatorChar()),
                    ),
                )
            } else {
                messages.showError(context.getString(R.string.settings_no_readings))
            }
            settingUpright = false
        }
    }

    SettingsSection(stringResource(R.string.settings_leanlogger)) {
        LeanLoggerHint(R.string.settings_leanlogger_hint)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_leanlogger_record), style = MaterialTheme.typography.bodyLarge)
            Switch(
                checked = enabled,
                onCheckedChange = {
                    when {
                        !it -> set(false)
                        LeanLoggerRecorder.hasPermission(context) -> set(true)
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> permLauncher.launch(
                            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
                        )
                    }
                },
            )
        }
        if (enabled) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_leanlogger_raw), style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = recordRaw,
                    onCheckedChange = { LeanLoggerRecorder.recordRaw = it; recordRaw = it },
                )
            }
            LeanLoggerHint(R.string.settings_leanlogger_raw_hint)
            ChoiceRow(
                options = listOf(
                    stringResource(R.string.settings_leanlogger_usb_rear),
                    stringResource(R.string.settings_leanlogger_usb_forward),
                ),
                selectedIndex = mount.ordinal,
                onSelect = {
                    val m = LeanLoggerMount.entries[it]
                    LeanLoggerRecorder.mount = m
                    mount = m
                },
            )
            TextButton(
                enabled = hasReading && !settingUpright,
                onClick = { settingUpright = true },
            ) { Text(stringResource(R.string.settings_leanlogger_upright)) }
        }
    }
}

@Composable
private fun LeanLoggerHint(@StringRes id: Int) = Text(
    stringResource(id),
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

/**
 * Corrects for a handlebar mount that isn't perfectly plumb with the bike:
 * left uncalibrated, that tilt adds a constant offset to every lean reading
 * (a rider going dead straight would see a nonzero lean). Sampled with the
 * bike upright and the engine off — it's a fixed mechanical misalignment
 * between phone and bike, not something that needs capturing on the move.
 */
@Composable
internal fun LeanCalibrationSection() {
    val context = LocalContext.current
    val offsetDeg by Settings.leanOffsetDeg.collectAsStateWithLifecycle()
    val messages = LocalAppMessages.current
    var calibrating by remember { mutableStateOf(false) }

    if (calibrating) {
        LaunchedEffect(Unit) {
            val sensorManager = context.getSystemService(SensorManager::class.java)
            val sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (sensor == null) {
                messages.showError(context.getString(R.string.settings_no_rotation_sensor))
                calibrating = false
                return@LaunchedEffect
            }
            val samples = mutableListOf<Double>()
            val rotationMatrix = FloatArray(9)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    // Same formula as TripTrackingService's sensorListener —
                    // raw, uncorrected angle; that's what we're solving for.
                    val upX = -rotationMatrix[6]
                    val upY = rotationMatrix[7]
                    samples += Math.toDegrees(atan2(upX, upY).toDouble())
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                    // Accuracy changes do not affect the lean average.
                }
            }
            sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            // finally: leaving Settings cancels the effect at the delay (#897).
            try { delay(2000) } finally { sensorManager.unregisterListener(listener) }
            if (samples.isNotEmpty()) {
                val avg = samples.average()
                Settings.setLeanOffsetDeg(avg.toFloat())
                val offset = formatFixed(avg, 1, Settings.decimalSeparatorChar())
                messages.showNotice(context.getString(R.string.settings_calibrated, offset))
            } else {
                messages.showError(context.getString(R.string.settings_no_readings))
            }
            calibrating = false
        }
    }

    SettingsSection(stringResource(R.string.settings_vehicle_mounting)) {
        Text(
            stringResource(R.string.settings_mounting_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(
                R.string.settings_current_offset,
                formatFixed(offsetDeg.toDouble(), 1, Settings.decimalSeparatorChar()),
            ),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Bold,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                enabled = !calibrating,
                onClick = { calibrating = true },
            ) { Text(stringResource(if (calibrating) R.string.settings_calibrating else R.string.settings_calibrate)) }
            if (offsetDeg != 0f) {
                TextButton(onClick = {
                    Settings.setLeanOffsetDeg(0f)
                }) { Text(stringResource(R.string.settings_reset)) }
            }
        }
    }
}

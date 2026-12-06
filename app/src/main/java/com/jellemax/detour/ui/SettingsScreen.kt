package com.jellemax.detour.ui

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.ble.BleNavServer
import com.jellemax.detour.data.syncQuietly
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.RoutingEncodedValue
import com.jellemax.detour.data.RoutingSupport
import com.jellemax.detour.nav.Destination
import com.jellemax.detour.presentation.formatFixed
import com.jellemax.detour.ui.settings.LicencesScreen
import com.jellemax.detour.ui.settings.NotificationsSection
import com.jellemax.detour.ui.settings.ProblemReportScreen
import com.jellemax.detour.data.SyncClient
import com.jellemax.detour.data.TraceStore
import com.jellemax.detour.tracking.TripTrackingService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.atan2

/**
 * The title each Settings destination shows in its own top bar.
 *
 * Exhaustive over [Destination.SettingsSpoke], so adding a spoke without giving
 * it a title does not compile. This replaced `SettingsPage`, an enum that carried
 * both the title and a hand-maintained `depth` — the depth is gone with the
 * inference it fed.
 */
// internal, not private: SettingsHub.kt is a second file in this package
// holding the Settings root, and it calls this to title each row.
@Composable
internal fun spokeTitle(spoke: Destination.SettingsSpoke): String = stringResource(
    when (spoke) {
        Destination.SettingsAppearanceMap -> R.string.settings_spoke_appearance_map
        Destination.SettingsTrackingVehicles -> R.string.settings_spoke_tracking_vehicles
        Destination.SettingsNavigation -> R.string.settings_spoke_navigation
        Destination.SettingsFog -> R.string.settings_spoke_fog
        Destination.SettingsDisplaysMedia -> R.string.settings_spoke_displays_media
        Destination.SettingsServersSync -> R.string.settings_spoke_servers_sync
        Destination.SettingsObd2 -> R.string.settings_spoke_obd2
        Destination.SettingsLicences -> R.string.settings_spoke_licences
        is Destination.SettingsProblemReport -> R.string.settings_spoke_problem_report
    },
)

/**
 * The Scaffold every Settings destination shares.
 *
 * One per destination rather than one wrapping an inner animation, which is the
 * whole of the change: the top bar now belongs to the screen and travels with it,
 * the way `HistoryScreen.kt` and `BadgesScreen.kt` have always worked. Settings
 * was the only push in the app where the bar stayed put and the title snapped.
 *
 * A consequence worth naming rather than discovering: `pinnedScrollBehavior` is
 * created per destination now, where one instance used to be shared across the
 * root and all six spokes. Opening a spoke after scrolling another no longer
 * inherits its scrolled container colour. The scroll *position* was already
 * per-spoke — #66 put `rememberScrollState()` inside the animated lambda — so
 * only the bar's own state changes hands.
 */
// internal, not private: SettingsHub.kt is a second file in this package
// holding the Settings root, and it shares this scaffold rather than
// duplicating it.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScaffold(
    title: String,
    onBack: () -> Unit,
    spacing: Dp,
    // Hoisted, not just remembered here, so a spoke can scroll itself: the
    // Servers & sync status rows jump to the section they summarise, and that
    // needs the same ScrollState the column is scrolling.
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = { SubScreenTopBar(title, onBack, scrollBehavior) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/**
 * One spoke, with its own top bar.
 *
 * The `when` is exhaustive over [Destination.SettingsSpoke] rather than over the
 * whole app's destinations, which is what the sealed sub-interface buys: a new
 * spoke fails to compile here until it is rendered.
 */
@Composable
fun SettingsSpokeScreen(
    spoke: Destination.SettingsSpoke,
    onBack: () -> Unit,
    onNavigate: (Destination.SettingsSpoke) -> Unit,
) {
    val context = LocalContext.current
    val theme by Settings.theme.collectAsStateWithLifecycle()
    val decimalSeparator by Settings.decimalSeparator.collectAsStateWithLifecycle()
    val autoDetect by Settings.autoDetectDrives.collectAsStateWithLifecycle()
    val scrollState = rememberScrollState()

    SettingsScaffold(spokeTitle(spoke), onBack, spacing = 16.dp, scrollState = scrollState) {
        when (spoke) {
            Destination.SettingsAppearanceMap -> {
                AppearanceSection(theme, decimalSeparator)
                MapIconSection()
                RouteColorSection(theme)
                MapSection()
            }
            Destination.SettingsTrackingVehicles -> {
                TrackingSection(autoDetect, context)
                VehicleSection()
                LeanCalibrationSection()
            }
            Destination.SettingsNavigation -> NavigationSpoke()
            Destination.SettingsFog -> FogSection(context)
            Destination.SettingsDisplaysMedia -> {
                NotificationsSection()
                ExternalDisplaySection()
                NowPlayingSection()
            }
            Destination.SettingsServersSync -> {
                ServersSyncSpoke(scrollState)
                DiagnosticsSection(onReportProblem = { onNavigate(Destination.SettingsProblemReport()) })
            }
            Destination.SettingsObd2 -> Obd2PairingScreen()
            Destination.SettingsLicences -> LicencesScreen()
            is Destination.SettingsProblemReport -> ProblemReportScreen(onClose = onBack, withCrash = spoke.withCrash)
        }
    }
}

@Composable
private fun navAppLabel(app: Settings.NavApp): String = when (app) {
    Settings.NavApp.ASK -> stringResource(R.string.settings_nav_ask)
    Settings.NavApp.IN_APP -> stringResource(R.string.settings_nav_in_app)
    // Product names, the same in every language.
    Settings.NavApp.GOOGLE_MAPS -> "Google Maps"
    Settings.NavApp.WAZE -> "Waze"
    Settings.NavApp.OTHER -> stringResource(R.string.settings_nav_other)
}

@Composable
internal fun NavigationSection() {
    val avoidHighways by Settings.avoidHighways.collectAsStateWithLifecycle()
    val avoidSmallRoads by Settings.avoidSmallRoads.collectAsStateWithLifecycle()
    val avoidTolls by Settings.avoidTolls.collectAsStateWithLifecycle()
    val avoidFerries by Settings.avoidFerries.collectAsStateWithLifecycle()
    val avoidUnpaved by Settings.avoidUnpaved.collectAsStateWithLifecycle()
    // The last answer straight away, then the server's current one: opening
    // this spoke is when a rider looks for these options, so it asks again
    // rather than trusting an answer from before a graph rebuild.
    var routingSupport by remember { mutableStateOf(RoutingSupport.known()) }
    LaunchedEffect(Unit) {
        runCatching { RoutingSupport.refresh() }
        routingSupport = RoutingSupport.known()
    }
    val preferredNavApp = goNavApp()
    val voiceGuidance by Settings.voiceGuidance.collectAsStateWithLifecycle()
    SettingsSection(stringResource(R.string.settings_spoke_navigation)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_voice), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.settings_voice_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = voiceGuidance,
                onCheckedChange = { Settings.setVoiceGuidance(it) },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_remembered_nav), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.settings_remembered_nav_hint, navAppLabel(preferredNavApp)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (preferredNavApp != Settings.NavApp.ASK) {
                TextButton(onClick = { Settings.setPreferredNavApp(Settings.NavApp.ASK) }) {
                    Text(stringResource(R.string.settings_reset))
                }
            }
        }
        AvoidRow(
            title = stringResource(R.string.settings_avoid_highways),
            hint = stringResource(R.string.settings_avoid_highways_hint),
            checked = avoidHighways,
            onCheckedChange = { Settings.setAvoidHighways(it) },
        )
        AvoidRow(
            title = stringResource(R.string.settings_avoid_small_roads),
            hint = stringResource(R.string.settings_avoid_small_roads_hint),
            checked = avoidSmallRoads,
            onCheckedChange = { Settings.setAvoidSmallRoads(it) },
        )
        AvoidRow(
            title = stringResource(R.string.settings_avoid_tolls),
            hint = stringResource(R.string.settings_avoid_tolls_hint),
            checked = avoidTolls,
            onCheckedChange = { Settings.setAvoidTolls(it) },
            supported = RoutingEncodedValue.TOLL in routingSupport.orEmpty(),
        )
        AvoidRow(
            title = stringResource(R.string.settings_avoid_ferries),
            hint = stringResource(R.string.settings_avoid_ferries_hint),
            checked = avoidFerries,
            onCheckedChange = { Settings.setAvoidFerries(it) },
            supported = RoutingEncodedValue.ROAD_ENVIRONMENT in routingSupport.orEmpty(),
        )
        AvoidRow(
            title = stringResource(R.string.settings_avoid_unpaved),
            hint = stringResource(R.string.settings_avoid_unpaved_hint),
            checked = avoidUnpaved,
            onCheckedChange = { Settings.setAvoidUnpaved(it) },
            supported = RoutingEncodedValue.SURFACE in routingSupport.orEmpty(),
        )
    }
}

/**
 * One avoid switch. An option the routing server's graph can't express
 * ([supported] false) shows off and disabled, with the reason in place of its
 * hint, rather than being sent and failing every route (#587).
 */
@Composable
private fun AvoidRow(
    title: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    supported: Boolean = true,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (supported) hint else stringResource(R.string.settings_avoid_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked && supported,
            onCheckedChange = onCheckedChange,
            enabled = supported,
        )
    }
}

@Composable
private fun FogSection(context: Context) {
    val fogRadius by Settings.fogRadiusMeters.collectAsStateWithLifecycle()
    val shareFog by Settings.shareFog.collectAsStateWithLifecycle()
    var confirmReset by remember { mutableStateOf(false) }

    SettingsSection(stringResource(R.string.settings_spoke_fog)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(R.string.settings_reveal_radius), style = MaterialTheme.typography.bodyLarge)
            Text(
                "${fogRadius.toInt()} m",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
            )
        }
        Slider(
            value = fogRadius,
            onValueChange = { Settings.setFogRadiusMeters(it) },
            valueRange = 100f..500f,
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_share_fog), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.settings_share_fog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = shareFog,
                onCheckedChange = {
                    Settings.setShareFog(it)
                    // Tell the server now: leaving it to the next trip sync
                    // would keep serving traces after the switch went off.
                    SyncClient.syncQuietly()
                },
            )
        }
    }

    // Danger action at the bottom of its own spoke, same as before — just no
    // longer sharing a card with the rest of the fog settings.
    TextButton(onClick = { confirmReset = true }) {
        Text(stringResource(R.string.settings_reset_explored), color = MaterialTheme.colorScheme.error)
    }

    if (confirmReset) {
        ConfirmDialog(
            title = stringResource(R.string.settings_reset_explored_title),
            text = stringResource(R.string.settings_reset_explored_text),
            confirmLabel = stringResource(R.string.settings_reset),
            onConfirm = { TraceStore.clear() },
            onDismiss = { confirmReset = false },
        )
    }
}

/**
 * Broadcasts turn-by-turn state over BLE for an external display (e.g. a
 * handlebar-mounted screen). Needs BLUETOOTH_CONNECT
 * (Android 12+ split BLUETOOTH into scoped runtime permissions) and
 * BLUETOOTH_ADVERTISE to advertise the phone as a connectable peripheral.
 */
@Composable
private fun ExternalDisplaySection() {
    val context = LocalContext.current
    val enabled by Settings.externalDisplayEnabled.collectAsStateWithLifecycle()
    var hasPerm by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(
                        context, Manifest.permission.BLUETOOTH_ADVERTISE,
                    ) == PackageManager.PERMISSION_GRANTED),
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasPerm = results.values.all { it }
        if (hasPerm) {
            Settings.setExternalDisplayEnabled(true)
            BleNavServer.start(context)
        }
    }

    SettingsSection(stringResource(R.string.settings_external_display)) {
        Text(
            stringResource(R.string.settings_external_display_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasPerm) {
            TextButton(onClick = {
                permLauncher.launch(
                    arrayOf(
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                    ),
                )
            }) { Text(stringResource(R.string.settings_allow_bluetooth)) }
            return@SettingsSection
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_broadcast_external), style = MaterialTheme.typography.bodyLarge)
            Switch(
                checked = enabled,
                onCheckedChange = {
                    Settings.setExternalDisplayEnabled(it)
                    if (it) BleNavServer.start(context) else BleNavServer.stop(context)
                },
            )
        }
    }
}

/**
 * Relays now-playing (title, artist, position, playback state) to the same
 * external display, sourced from [com.jellemax.detour.media.MediaListenerService].
 *
 * Unlike Bluetooth, this can't be requested as a runtime permission dialog —
 * "notification access" is an app-ops grant the user has to flip in system
 * Settings themselves. [NotificationManagerCompat.getEnabledListenerPackages]
 * is the only way to check whether it's already on; there's no callback for
 * when it changes, so the check re-runs on every recomposition after
 * returning from Settings ([ON_RESUME]).
 */
@Composable
private fun NowPlayingSection() {
    val context = LocalContext.current
    var hasAccess by remember {
        mutableStateOf(
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName),
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = NotificationManagerCompat.getEnabledListenerPackages(context)
                    .contains(context.packageName)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsSection(stringResource(R.string.settings_now_playing)) {
        Text(
            stringResource(R.string.settings_now_playing_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasAccess) {
            TextButton(onClick = {
                // Fully qualified: this file already imports the app's own
                // Settings object, which would otherwise shadow the platform one.
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                )
            }) { Text(stringResource(R.string.settings_allow_notification_access)) }
            return@SettingsSection
        }
        Text(
            stringResource(R.string.settings_now_playing_enabled),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** internal, not private: SettingsDiagnostics.kt is a second file in this
 *  package holding a section, because this one is already past the 1000-line
 *  limit. Duplicating the card there would let the two drift.
 *
 *  The header sits above the card, not inside it, so a settings group reads the
 *  same as the You screen's RIDES group — one design, one definition. The title
 *  is uppercased here rather than at all 16 call sites. */
@Composable
internal fun SettingsSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(title.uppercase())
        ListCard {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                content()
            }
        }
    }
}

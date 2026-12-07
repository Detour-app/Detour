package com.jellemax.detour.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.RoutingEncodedValue
import com.jellemax.detour.data.RoutingSupport
import com.jellemax.detour.nav.Destination
import com.jellemax.detour.ui.settings.LicencesScreen
import com.jellemax.detour.ui.settings.NotificationsSection
import com.jellemax.detour.ui.settings.ProblemReportScreen
import com.jellemax.detour.data.SyncClient
import com.jellemax.detour.data.TraceStore
import kotlinx.coroutines.launch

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

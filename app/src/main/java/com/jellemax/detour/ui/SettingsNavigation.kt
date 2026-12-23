package com.jellemax.detour.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.RoutingEncodedValue
import com.jellemax.detour.data.RoutingSupport
import com.jellemax.detour.data.Settings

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

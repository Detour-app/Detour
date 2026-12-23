package com.jellemax.detour.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.jellemax.detour.R
import com.jellemax.detour.ui.LocalAppMessages
import com.jellemax.detour.ui.SettingsSection

/**
 * Attribution for every open dataset the app ships with, required by ODbL's
 * attribution/share-alike terms (issue #371). MapLibre's own basemap
 * attribution button (the map's ⓘ, wired in `RetainedMap.kt`) covers only the
 * basemap tiles — a different dataset from the camera-data overlay this
 * screen accounts for, and not something app code populates.
 *
 * One section per source rather than one paragraph, so a future source (an
 * official portal, per #303's phasing) is one more [LicenceSection] call, not
 * a rewrite.
 */
@Composable
fun LicencesScreen() {
    LicenceSection(
        name = "OpenStreetMap",
        text = stringResource(R.string.settings_licence_osm),
        url = "https://www.openstreetmap.org/copyright",
    )
    LicenceSection(
        name = "lufop.net",
        text = stringResource(R.string.settings_licence_lufop),
        url = "https://lufop.net/mentions-legales/",
    )
    // The night basemap is a recoloured copy shipped in assets (#1157); its
    // full notice sits beside it in map-style-night.LICENSE.md.
    LicenceSection(
        name = "OpenFreeMap dark",
        text = stringResource(R.string.settings_licence_night_style),
        url = "https://github.com/hyperknot/openfreemap-styles/blob/main/styles/dark/LICENSE.md",
    )
}

@Composable
private fun LicenceSection(name: String, text: String, url: String) {
    val context = LocalContext.current
    // §5.4: a tap that failed. No Retry — with no browser it fails the same way again.
    val messages = LocalAppMessages.current
    SettingsSection(name) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: ActivityNotFoundException) {
                messages.showError(context.getString(R.string.settings_no_app_to_open, url))
            }
        }) { Text(stringResource(R.string.settings_view_licence)) }
    }
}

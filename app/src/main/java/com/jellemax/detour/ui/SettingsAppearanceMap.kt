package com.jellemax.detour.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.RouteColors
import com.jellemax.detour.data.Settings
import com.jellemax.detour.presentation.formatFixed
import com.jellemax.detour.ui.settings.DimMapWhenIdleRow

@Composable
internal fun AppearanceSection(theme: Settings.Theme, separator: Settings.DecimalSeparator) {
    SettingsSection(stringResource(R.string.settings_appearance)) {
        val themes = Settings.Theme.entries
        ChoiceRow(
            options = themes.map { t ->
                stringResource(
                    when (t) {
                        Settings.Theme.SYSTEM -> R.string.settings_theme_system
                        Settings.Theme.LIGHT -> R.string.settings_theme_light
                        Settings.Theme.DARK -> R.string.settings_theme_dark
                        Settings.Theme.AUTO -> R.string.settings_theme_auto
                    },
                )
            },
            selectedIndex = themes.indexOf(theme),
            onSelect = { Settings.setTheme(themes[it]) },
        )
        if (theme == Settings.Theme.AUTO) {
            Text(
                stringResource(R.string.settings_theme_auto_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text(stringResource(R.string.settings_decimal_separator), style = MaterialTheme.typography.bodyLarge)
        val separators = Settings.DecimalSeparator.entries
        ChoiceRow(
            options = separators.map { d ->
                when (d) {
                    Settings.DecimalSeparator.SYSTEM -> stringResource(R.string.settings_decimal_system)
                    Settings.DecimalSeparator.POINT -> "1.2"
                    Settings.DecimalSeparator.COMMA -> "1,2"
                }
            },
            selectedIndex = separators.indexOf(separator),
            onSelect = { Settings.setDecimalSeparator(separators[it]) },
        )
        Text(
            stringResource(R.string.settings_decimal_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Waze-style picker for the marker drawn at your own position. A horizontal
 *  strip rather than a grid: this sits inside a vertically scrolling page,
 *  where a lazy grid has to be given a fixed height before it will lay out at
 *  all. */
@Composable
internal fun MapIconSection() {
    val mapIcon by Settings.mapIcon.collectAsStateWithLifecycle()
    SettingsSection(stringResource(R.string.settings_marker)) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Settings.MapIcon.entries.forEach { icon ->
                val selected = icon == mapIcon
                val shape = RoundedCornerShape(14.dp)
                Column(
                    Modifier
                        .width(86.dp)
                        .clip(shape)
                        .background(
                            if (selected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .border(
                            BorderStroke(
                                if (selected) 2.dp else 1.dp,
                                if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            shape,
                        )
                        .clickable { Settings.setMapIcon(icon) }
                        .padding(vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Image(
                        painterResource(mapIconDrawable(icon)),
                        contentDescription = mapIconLabel(icon),
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        mapIconLabel(icon),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        Text(
            stringResource(R.string.settings_marker_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Route line colour. Same horizontal strip as [MapIconSection], and for the
 *  same reason — a lazy grid inside this scrolling page needs a fixed height
 *  before it will lay out at all.
 *
 *  Each swatch is drawn in two halves, driven on the left and ahead on the
 *  right, because that is the pair the map actually uses: picking a colour
 *  also picks what the road behind you fades to, and the two are resolved
 *  against the current basemap (see [RouteColors]), so THEME previews as the
 *  amber or the blue it will really be. */
@Composable
internal fun RouteColorSection(theme: Settings.Theme) {
    val routeColor by Settings.routeColor.collectAsStateWithLifecycle()
    val darkTheme = isAppDarkTheme(theme)
    SettingsSection(stringResource(R.string.settings_route_line)) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Settings.RouteColor.entries.forEach { color ->
                val selected = color == routeColor
                val shape = RoundedCornerShape(14.dp)
                Column(
                    Modifier
                        .width(78.dp)
                        .clip(shape)
                        .background(
                            if (selected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .border(
                            BorderStroke(
                                if (selected) 2.dp else 1.dp,
                                if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            shape,
                        )
                        .clickable { Settings.setRouteColor(color) }
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(RoundedCornerShape(7.dp)),
                    ) {
                        Spacer(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(hexColor(RouteColors.drivenHex(color, darkTheme))),
                        )
                        Spacer(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(hexColor(RouteColors.hex(color, darkTheme))),
                        )
                    }
                    Text(
                        RouteColors.label(color),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        Text(
            stringResource(R.string.settings_route_line_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** `#RRGGBB` from [RouteColors] as a Compose colour. */
private fun hexColor(hex: String): Color = Color(android.graphics.Color.parseColor(hex))

@Composable
internal fun MapSection() {
    val defaultZoom by Settings.defaultZoom.collectAsStateWithLifecycle()
    SettingsSection(stringResource(R.string.settings_map)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(R.string.settings_default_zoom), style = MaterialTheme.typography.bodyLarge)
            Text(
                formatFixed(defaultZoom.toDouble(), 1, Settings.decimalSeparatorChar()),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
            )
        }
        Slider(
            value = defaultZoom,
            onValueChange = { Settings.setDefaultZoom(it) },
            valueRange = Settings.DEFAULT_ZOOM_MIN..Settings.DEFAULT_ZOOM_MAX,
        )
        Text(
            stringResource(R.string.settings_default_zoom_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OfflineTilesRow()
        DimMapWhenIdleRow()
    }
}

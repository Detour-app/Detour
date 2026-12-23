package com.jellemax.detour.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.jellemax.detour.data.RouteColors

/**
 * The Graphite identity: warm graphite grounds with a single amber accent by
 * night, a cool white ground with a deep amber accent by day (#1158). Replaces
 * Material You dynamic colour so the app has its own look instead of the
 * wallpaper's. Blue stays for the route line and location dot, where riders
 * expect it: see [RouteBlue].
 */

// Night — warm graphite + amber.
val GraphiteDark = darkColorScheme(
    primary = Color(0xFFE8B04B),
    onPrimary = Color(0xFF241C08),
    primaryContainer = Color(0xFF4A3A16),
    onPrimaryContainer = Color(0xFFF6DFAE),
    secondary = Color(0xFFC9B58A),
    onSecondary = Color(0xFF2A2410),
    // Light enough to read as a pill against surfaceContainer (0xFF1F231A) —
    // the old 0xFF2E2A1E made the nav-bar selection nearly invisible.
    secondaryContainer = Color(0xFF3D3728),
    onSecondaryContainer = Color(0xFFEAE0C6),
    tertiary = Color(0xFFE8B04B),
    onTertiary = Color(0xFF241C08),
    tertiaryContainer = Color(0xFF3A3016),
    onTertiaryContainer = Color(0xFFF3E4BE),
    background = Color(0xFF14170F),
    onBackground = Color(0xFFEDE9DB),
    surface = Color(0xFF191C14),
    onSurface = Color(0xFFEDE9DB),
    surfaceVariant = Color(0xFF2A2E22),
    onSurfaceVariant = Color(0xFFB7AF98),
    surfaceContainerLowest = Color(0xFF101309),
    surfaceContainerLow = Color(0xFF1A1E15),
    surfaceContainer = Color(0xFF1F231A),
    surfaceContainerHigh = Color(0xFF24281D),
    surfaceContainerHighest = Color(0xFF2C3025),
    outline = Color(0xFF6E6A58),
    outlineVariant = Color(0xFF464A3A),
    error = Color(0xFFE4533A),
    onError = Color(0xFF2A0E08),
    errorContainer = Color(0xFF5A2317),
    onErrorContainer = Color(0xFFFBD8CE),
    inverseSurface = Color(0xFFEDE9DB),
    inverseOnSurface = Color(0xFF1A1E15),
    inversePrimary = Color(0xFFB87A1B),
)

// Day — cool white + deep amber (contrast-checked on white).
val GraphiteLight = lightColorScheme(
    // Not the issue's #B26A00: white on that is 4.24:1, under AA's 4.5:1 for
    // button labels. #A86400 is 4.68:1 and reads as the same amber.
    primary = Color(0xFFA86400),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFE8C7),
    onPrimaryContainer = Color(0xFF4A2B00),
    secondary = Color(0xFF7A5C2E),
    onSecondary = Color(0xFFFFFFFF),
    // Deep enough to read as a pill against surfaceContainer (0xFFEDF3FA).
    secondaryContainer = Color(0xFFF1DDB8),
    onSecondaryContainer = Color(0xFF3A2A10),
    tertiary = Color(0xFFA86400),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFE8C7),
    onTertiaryContainer = Color(0xFF4A2B00),
    background = Color(0xFFF6F9FD),
    onBackground = Color(0xFF1A1C20),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1C20),
    surfaceVariant = Color(0xFFE3EAF3),
    onSurfaceVariant = Color(0xFF56606E),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3F7FC),
    surfaceContainer = Color(0xFFEDF3FA),
    surfaceContainerHigh = Color(0xFFE7EEF7),
    surfaceContainerHighest = Color(0xFFE0E9F3),
    outline = Color(0xFF8A96A6),
    outlineVariant = Color(0xFFCAD5E3),
    error = Color(0xFFD32F2F),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFADAD5),
    onErrorContainer = Color(0xFF5A1710),
    inverseSurface = Color(0xFF2A2F36),
    inverseOnSurface = Color(0xFFEDF3FA),
    inversePrimary = Color(0xFFE8B04B),
)

/** The turn banner's slab and its content: dark in both themes, because the
 *  dark scheme's `inverseSurface` is cream and would glare at night. */
val NavSlab = Color(0xFF1A1E15)
val NavSlabContent = Color.White

/** The day route line and location dot: blue by convention, so the amber
 *  primary does not paint the road. Parsed from [RouteColors.THEME_LIGHT] so
 *  the thumbnails and the map's THEME line cannot drift apart. */
val RouteBlue = Color(RouteColors.THEME_LIGHT.removePrefix("#").toLong(16) or 0xFF000000)

/** Colour for a route line drawn in the UI: amber by night (the primary), blue
 *  by day, where the primary is amber but a route stays blue. */
@Composable
fun routeInk(): Color {
    val scheme = MaterialTheme.colorScheme
    return if (scheme.background.luminance() < 0.5f) scheme.primary else RouteBlue
}

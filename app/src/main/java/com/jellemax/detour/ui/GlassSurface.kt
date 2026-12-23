package com.jellemax.detour.ui

import androidx.compose.foundation.border
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * The glass look for what floats over the live map. Cards, sheets and banners
 * carry text or controls, so they are opaque: with no backdrop blur (unreliable
 * over the GL map surface) a translucent card lets map labels read through as
 * ghost words beside real ones. Only small controls (locate, compass, fog)
 * stay translucent, since nothing on them is read. The hairline border and
 * elevation keep the floating look.
 */
private const val CONTROL_ALPHA = 0.92f

/** Card colours for an overlay that carries text: opaque surface, normal on-surface text. */
@Composable
fun glassCardColors(): CardColors = CardDefaults.cardColors(
    containerColor = MaterialTheme.colorScheme.surface,
    contentColor = MaterialTheme.colorScheme.onSurface,
)

/** Translucent container for a small map control, so the buttons don't punch
 *  solid holes in the map. Not for anything that carries text to read. */
@Composable
fun glassContainerColor() =
    MaterialTheme.colorScheme.surface.copy(alpha = CONTROL_ALPHA)

/** The hairline edge highlight that sells the glass. Apply with the same shape
 *  the card is clipped to. */
@Composable
fun Modifier.glassBorder(shape: Shape): Modifier = border(
    width = 1.dp,
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    shape = shape,
)

package com.jellemax.detour.ui

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp

/** The only place `ui/` sets a text size. Pick a role by what the text is;
 *  weight and colour stay at the call site. */
internal object DetourType {
    private val material = Typography()

    /** The speed dial. Tabular figures, so it doesn't shift as digits change. */
    val hud = material.headlineMedium.copy(fontSize = 36.sp, lineHeight = 38.sp, fontFeatureSettings = TABULAR)

    /** [hud] shrunk to fit at a large font scale. */
    val hudAutoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = hud.fontSize)

    /** A screen or panel heading. */
    val title = material.titleMedium.copy(fontSize = 18.sp)

    /** A number the screen is about, next to its words. Tabular like [hud]. */
    val stat = material.titleLarge.copy(fontSize = 20.sp, lineHeight = 24.sp, fontFeatureSettings = TABULAR)

    /** [stat] shrunk to fit at a large font scale. */
    val statAutoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = stat.fontSize)

    /** Row names and running text. */
    val body = material.bodyMedium

    /** Button text, counters, one-line summaries. */
    val label = material.labelMedium.copy(fontSize = 13.sp)

    /** Subtitles, legends, tile footnotes. */
    val caption = material.labelSmall

    /** Badge grid labels: nothing there goes under 12 sp. */
    val badgeCaption = material.labelSmall.copy(fontSize = 12.sp)

    /** A badge's name, on up to two lines. */
    val badgeTitle = material.labelSmall.copy(fontSize = 12.5.sp, letterSpacing = 0.sp)

    /** Digits inside a round speed-limit sign: sized by the sign, not by a role. */
    fun speedSign(diameter: Dp): TextStyle = TextStyle(fontSize = (diameter.value * 0.38f).sp)

    /** [style] shrunk or grown by [factor], for a control that must fit a fixed width. */
    fun scaled(style: TextStyle, factor: Float): TextStyle = style.copy(fontSize = style.fontSize * factor)
}

/** The share card's sizes. It is a fixed 1080px export drawn at density 1, so
 *  these are pixels, and the screen roles above would be far too small on it. */
internal object CardType {
    val hero = TextStyle(fontSize = 72.sp)
    val heroDefault = TextStyle(fontSize = 56.sp)
    val posterTitle = TextStyle(fontSize = 40.sp)
    val value = TextStyle(fontSize = 30.sp)
    val summary = TextStyle(fontSize = 28.sp)
    val eyebrow = TextStyle(fontSize = 24.sp)
    val label = TextStyle(fontSize = 20.sp)
    val smallLabel = TextStyle(fontSize = 16.sp)
    val wordmark = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
    val attribution = TextStyle(fontSize = 12.sp)
}

/** [role] over the ambient style, so line height and tracking stay what a bare `Text` gets. */
@Composable
@ReadOnlyComposable
internal fun cardText(role: TextStyle): TextStyle = LocalTextStyle.current.merge(role)

private const val TABULAR = "tnum"

package com.jellemax.detour.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.ble.LeanLoggerRecorder
import com.jellemax.detour.presentation.LeanGaugeState
import com.jellemax.detour.presentation.LeanGaugeTracker
import kotlin.math.cos
import kotlin.math.sin

/** The only reader of [LeanLoggerRecorder.gauge]. The flow ticks at up to
 *  10 Hz; collected here, a tick recomposes this slot and nothing around it —
 *  [SpeedIsland] must not read it (#900). Draws nothing for null: car trips,
 *  moto trips without the sensor and the no-trip map look exactly as before. */
@Composable
internal fun LeanGaugeSlot() {
    val state by LeanLoggerRecorder.gauge.collectAsStateWithLifecycle()
    state?.let { LeanGauge(it) }
}

/** Live lean under the speed island: a ±[LeanGaugeTracker.DIAL_MAX_DEG] half
 *  dial whose needle tilts by the lean itself, ▲ marks at this trip's deepest
 *  left and right, the digits and a sensor badge. Theme text inks only, no
 *  colour coding. [LeanGaugeState.lost] greys the needle and digits in place
 *  rather than hiding the gauge, so the map doesn't jump on a dropout. */
@Composable
internal fun LeanGauge(state: LeanGaugeState, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val live = if (state.lost) muted.copy(alpha = LOST_ALPHA) else ink
    val dialMax = LeanGaugeTracker.DIAL_MAX_DEG
    // The needle stops at the dial's end; the digits still say the true lean.
    val needle by animateFloatAsState(
        targetValue = state.leanDeg.coerceIn(-dialMax, dialMax).toFloat(),
        animationSpec = tween(NEEDLE_ANIM_MS),
        label = "leanNeedle",
    )
    val readout = when {
        state.leanDeg > 0 -> stringResource(R.string.lean_gauge_right, state.leanDeg)
        state.leanDeg < 0 -> stringResource(R.string.lean_gauge_left, -state.leanDeg)
        else -> stringResource(R.string.lean_gauge_level)
    }
    val description = when {
        state.leanDeg > 0 -> stringResource(
            R.string.lean_gauge_description_right, state.leanDeg, state.maxLeftDeg, state.maxRightDeg,
        )
        state.leanDeg < 0 -> stringResource(
            R.string.lean_gauge_description_left, -state.leanDeg, state.maxLeftDeg, state.maxRightDeg,
        )
        else -> stringResource(R.string.lean_gauge_description_level, state.maxLeftDeg, state.maxRightDeg)
    }
    val badge = stringResource(if (state.lost) R.string.lean_gauge_lost else R.string.lean_gauge_sensor)
    val shape = RoundedCornerShape(CORNER)
    Card(
        modifier = modifier.width(ISLAND_WIDTH).glassBorder(shape)
            .clearAndSetSemantics { contentDescription = description; stateDescription = badge },
        shape = shape,
        colors = glassCardColors(),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.padding(top = 10.dp).width(DIAL_WIDTH).height(DIAL_HEIGHT)) {
                // Read here, in the draw phase: the 120 ms ease redraws the
                // canvas without recomposing anything.
                drawDial(needle, state.maxLeftDeg, state.maxRightDeg, dial = muted, needleInk = live, tickInk = ink)
            }
            Text(
                readout,
                style = DetourType.stat,
                maxLines = 1,
                softWrap = false,
                autoSize = DetourType.statAutoSize,
                fontWeight = FontWeight.Bold,
                color = live,
            )
            Text(
                badge,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                color = muted,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
    }
}

/** Pivot at the bottom centre; angles are degrees from vertical, + = right. */
private fun DrawScope.drawDial(
    needleDeg: Float,
    maxLeftDeg: Int,
    maxRightDeg: Int,
    dial: Color,
    needleInk: Color,
    tickInk: Color,
) {
    val dialMax = LeanGaugeTracker.DIAL_MAX_DEG
    val pivot = Offset(size.width / 2, size.height)
    val r = size.height
    val stroke = 2.dp.toPx()
    fun at(deg: Float, radius: Float): Offset {
        val rad = Math.toRadians(deg.toDouble())
        return Offset(pivot.x + radius * sin(rad).toFloat(), pivot.y - radius * cos(rad).toFloat())
    }
    // Compose arcs start at 3 o'clock and sweep clockwise: 270 is straight up.
    drawArc(
        color = dial.copy(alpha = DIAL_ALPHA),
        startAngle = 270f - dialMax,
        sweepAngle = 2f * dialMax,
        useCenter = false,
        topLeft = Offset(pivot.x - r + stroke / 2, stroke / 2),
        size = Size(2 * r - stroke, 2 * r - stroke),
        style = Stroke(stroke),
    )
    // ▲ inside the arc, pointing out at it; a zero peak would sit under the needle.
    val tickLen = 6.dp.toPx()
    val halfBase = 3.dp.toPx()
    listOf(-maxLeftDeg, maxRightDeg).filter { it != 0 }.forEach { peak ->
        val deg = peak.coerceIn(-dialMax, dialMax).toFloat()
        val rad = Math.toRadians(deg.toDouble())
        val side = Offset(cos(rad).toFloat(), sin(rad).toFloat()) * halfBase
        val tip = at(deg, r - stroke * 2)
        val base = at(deg, r - stroke * 2 - tickLen)
        drawPath(
            Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(base.x + side.x, base.y + side.y)
                lineTo(base.x - side.x, base.y - side.y)
                close()
            },
            color = tickInk,
        )
    }
    drawLine(needleInk, pivot, at(needleDeg, r - stroke), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
}

/** The island is a stadium; the gauge is taller than it is round, so softer corners. */
private val CORNER = 20.dp

/** A ±60° arc of radius h is 2·h·sin 60° ≈ 1.73 h wide: 52 x 30 fits the 72 dp island with margin. */
private val DIAL_WIDTH = 52.dp
private val DIAL_HEIGHT = 30.dp

private const val NEEDLE_ANIM_MS = 120
private const val LOST_ALPHA = 0.5f
private const val DIAL_ALPHA = 0.6f

@Preview(showBackground = true)
@Composable
private fun LeanGaugePreview() {
    MaterialTheme(colorScheme = GraphiteLight) {
        Surface { LeanGauge(LeanGaugeState(leanDeg = 24, maxLeftDeg = 38, maxRightDeg = 41, lost = false)) }
    }
}

@Preview(showBackground = true)
@Composable
private fun LeanGaugeLostPreview() {
    MaterialTheme(colorScheme = GraphiteLight) {
        Surface { LeanGauge(LeanGaugeState(leanDeg = 24, maxLeftDeg = 38, maxRightDeg = 41, lost = true)) }
    }
}

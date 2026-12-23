package com.jellemax.detour.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val HEADINGS = 8
private const val WEDGE_DEG = 360f / HEADINGS
private const val WEDGE_GAP_DEG = 2f

private val ROSE_SIZE = 200.dp
private val TARGET_SIZE = 48.dp
private val CENTRE_SIZE = 64.dp

/** From the rose's centre to the middle of the wedge ring; the ring is
 *  [TARGET_SIZE] thick, so it ends exactly at the rose's edge. */
private val RING_RADIUS = (ROSE_SIZE - TARGET_SIZE) / 2

/**
 * Which target a tap lands on: 0 is "Any" (the centre disc),
 * 1..8 the headings clockwise from north, null the corners and the gap
 * between disc and ring. [dx]/[dy] are from the centre, y pointing down.
 */
internal fun compassIndexAt(dx: Float, dy: Float, centre: Float, inner: Float, outer: Float): Int? {
    val distance = hypot(dx, dy)
    if (distance <= centre) return 0
    if (distance < inner || distance > outer) return null
    val bearing = Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())).toFloat()
    return (bearing / WEDGE_DEG).roundToInt().mod(HEADINGS) + 1
}

/**
 * The spin sheet's direction picker: eight wedges around an "Any" disc.
 * Index 0 is [anyLabel]; 1..8 follow [names] clockwise from north.
 *
 * The whole wedge takes a tap through the box's own gesture detector; the
 * 48 dp [selectable] nodes on top are what TalkBack and keyboards reach.
 */
@Composable
internal fun CompassRose(
    anyLabel: String,
    names: List<String>,
    shortNames: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnSelect by rememberUpdatedState(onSelect)
    val selectedColor = MaterialTheme.colorScheme.primary
    val idleColor = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(ROSE_SIZE)
                .selectableGroup()
                .pointerInput(Unit) {
                    detectTapGestures { tap ->
                        compassIndexAt(
                            dx = tap.x - size.width / 2f,
                            dy = tap.y - size.height / 2f,
                            centre = CENTRE_SIZE.toPx() / 2,
                            inner = (RING_RADIUS - TARGET_SIZE / 2).toPx(),
                            outer = ROSE_SIZE.toPx() / 2,
                        )?.let { currentOnSelect(it) }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(ROSE_SIZE)) {
                val radius = RING_RADIUS.toPx()
                val topLeft = Offset(center.x - radius, center.y - radius)
                repeat(HEADINGS) { i ->
                    drawArc(
                        color = if (selectedIndex == i + 1) selectedColor else idleColor,
                        // Canvas angles start at east, bearings at north.
                        startAngle = i * WEDGE_DEG - 90f - WEDGE_DEG / 2 + WEDGE_GAP_DEG / 2,
                        sweepAngle = WEDGE_DEG - WEDGE_GAP_DEG,
                        useCenter = false,
                        topLeft = topLeft,
                        size = Size(radius * 2, radius * 2),
                        style = Stroke(TARGET_SIZE.toPx()),
                    )
                }
                drawCircle(
                    color = if (selectedIndex == 0) selectedColor else idleColor,
                    radius = CENTRE_SIZE.toPx() / 2,
                )
            }
            // Sized to the drawn disc, not the 48 dp floor: room for the
            // label at large font scales, and TalkBack's focus box matches.
            RoseTarget(
                label = anyLabel,
                description = anyLabel,
                selected = selectedIndex == 0,
                modifier = Modifier.size(CENTRE_SIZE),
                onClick = { onSelect(0) },
            )
            repeat(HEADINGS) { i ->
                val bearing = Math.toRadians((i * WEDGE_DEG).toDouble())
                RoseTarget(
                    label = shortNames[i],
                    description = names[i],
                    selected = selectedIndex == i + 1,
                    // absoluteOffset: the canvas and the tap mapping are not
                    // mirrored in RTL, so the TalkBack targets must not be either.
                    modifier = Modifier.absoluteOffset(
                        x = RING_RADIUS * sin(bearing).toFloat(),
                        y = -RING_RADIUS * cos(bearing).toFloat(),
                    ),
                    onClick = { onSelect(i + 1) },
                )
            }
        }
    }
}

@Composable
private fun RoseTarget(
    label: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A caller's own size wins over this one (the outer size fixes the
    // constraints), so TARGET_SIZE is the floor, not a cap.
    Box(
        modifier
            .size(TARGET_SIZE)
            .clip(CircleShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            // The full name above is what gets read out, not "N E".
            modifier = Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

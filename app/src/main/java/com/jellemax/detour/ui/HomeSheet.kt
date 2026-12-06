package com.jellemax.detour.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Diversity3
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Work
import androidx.compose.material.icons.rounded.Casino
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jellemax.detour.R
import com.jellemax.detour.data.GeocodeResult
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.data.SavedPlace
import com.jellemax.detour.data.SavedPlaceKind
import com.jellemax.detour.presentation.homeShortcutPlaces

/**
 * How tall the sheet stands at `fontScale` 1, excluding the gesture inset it
 * consumes inside itself. Not measured — added up from what it draws, the way
 * the fitted-camera padding beside it is:
 *
 * ```
 *  26  drag handle      10 top + 4 handle + 12 bottom
 *  48  "Where to?" bar  SearchIsland's pill: its 48 dp trailing slot, which
 *                       holds a 40 dp avatar and sets the pill's height
 *  44  chip row         12 gap + 32 AssistChip
 *  92  card row         14 gap + 14 + 26 icon + 6 + 20 labelLarge + 12
 *  14  bottom padding
 * ---
 * 224, and 232 here to keep 8 dp of headroom over it.
 * ```
 *
 * Read by [rememberRetainedMap] to keep the basemap's attribution above the
 * sheet, which is a licence obligation rather than a cosmetic choice — so
 * re-derive this when the sheet's contents change, and prefer overshooting.
 */
internal val HOME_SHEET_HEIGHT = 232.dp

/**
 * How much taller the sheet gets per unit of `fontScale`. Only the text grows;
 * the handle, the paddings and the 26 dp card icon do not, so scaling
 * [HOME_SHEET_HEIGHT] as a whole would push the attribution ~180 dp up the map
 * at the largest accessibility setting to buy the ~48 dp actually needed.
 *
 * The three text runs that can grow the sheet, once each has overtaken the
 * fixed box it sits in: the 24 sp search field (past the 48 dp avatar slot), the
 * 20 sp chip label (past the 32 dp AssistChip minimum) and the 20 sp card
 * label, which grows from the start. 24 + 20 + 20 = 64 dp per unit — the
 * steepest the sheet ever grows, so `HOME_SHEET_HEIGHT + this * (fontScale -
 * 1)` stays at or above the real height at every scale, keeping the 8 dp of
 * headroom at scale 1 and at most ~24 dp more than needed at scale 2.
 */
internal val HOME_SHEET_FONT_SCALE_GROWTH = 64.dp

/** The prototype's `rgba(22,25,17,.96)` has no exact token. It sits between
 *  `surfaceContainerLowest` (0xFF101309) and `surfaceContainerLow` (0xFF1A1E15);
 *  the latter is the nearer of the two per channel, so that is the one used. */
private const val SHEET_ALPHA = 0.96f

/** How far a drag on a sheet handle (#205) has to travel before it counts as a
 *  swipe rather than an aborted tap or a scroll that started on the handle.
 *  Shared with [SpinSheet]'s handle in `SpinCards.kt`, same package. */
internal val SHEET_SWIPE_THRESHOLD = 24.dp

/** The length the Spin chip reads out while a loop is still on the map. */
internal fun loopDistanceLabel(route: RouteResult?): String? =
    route?.distanceMeters?.let { formatDistanceKm(it) }

/**
 * The map's idle home state: a bottom sheet carrying everywhere you might want
 * to go next — search, your saved places, the spin settings, Routes and Social.
 *
 * Replaces the spin dock, which was the map's resting bottom card and also the
 * phone's only travel-mode switch. That switch is gone with it; the mode still
 * reaches the tracking service through `Settings.tripMode`, which a saved
 * route's mode still writes.
 *
 * A `ColumnScope` extension, and it must be composed inside a Column whose
 * height is bounded: the sheet takes `weight(1f, fill = false)` so that, with
 * the keyboard up and the search results expanding *upward* out of the bar,
 * the results shrink instead of pushing the bar off the top of the screen.
 *
 * Save-pin lives on [NavigationDock] instead of here (#329): this sheet only
 * shows once there is *no* destination, which is exactly when there would be
 * nothing to save.
 *
 * @param loopDistance set while a loop is still on the map (the sheet was
 *   folded away to see it): the Spin chip reads it out, as the way back to that
 *   loop's Re-spin and Go.
 */
@Composable
internal fun ColumnScope.HomeSheet(
    username: String,
    onOpenHub: () -> Unit,
    searchOpen: Boolean,
    onSearchOpenChange: (Boolean) -> Unit,
    onPickDestination: (GeocodeResult) -> Unit,
    savedPlaces: List<SavedPlace>,
    onPickPlace: (SavedPlace) -> Unit,
    loopDistance: String?,
    onSpinSettings: () -> Unit,
    onOpenRoutes: () -> Unit,
    onOpenSocial: () -> Unit,
) {
    Surface(
        modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = SHEET_ALPHA),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        ),
    ) {
        Column(
            Modifier
                // The sheet runs to the very bottom edge, so the gesture inset
                // is consumed in here rather than by the slot above (#70's
                // padding, moved rather than dropped). Unioned with the IME so
                // the keyboard lifts the whole sheet — bar, results and all —
                // instead of covering the results that expand out of it.
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 16.dp)
                .padding(bottom = 14.dp),
        ) {
            DragHandle(onExpand = onSpinSettings)
            SearchIsland(
                open = searchOpen,
                onOpenChange = onSearchOpenChange,
                username = username,
                onAvatarClick = onOpenHub,
                onPick = onPickDestination,
                // Weighted so the results, which now grow upward out of the
                // bar, give way to the bar rather than the other way round.
                modifier = Modifier.weight(1f, fill = false),
            )
            // Home, Work and the rider's favourites, in a stable order — no
            // seed and no re-roll, so the row is the same every visit.
            val shortcuts = remember(savedPlaces) { homeShortcutPlaces(savedPlaces) }
            // Nothing below the bar survives a search: the results need the
            // room, and neither a shortcut nor a card is worth reaching for
            // with a half-typed query on screen.
            if (!searchOpen) {
                // Landscape: the two cards below would
                // stand the sheet ~70 dp taller on a screen ~390 dp high, into
                // the speed island above it, so they shrink to glyph chips at
                // the end of this row instead — and the row, in the narrower
                // landscape sheet, makes room for them (#738).
                val landscape = isLandscape()
                ShortcutChipRow(
                    places = if (landscape) shortcuts.take(LANDSCAPE_MAX_PLACES) else shortcuts,
                    onPick = onPickPlace,
                    loopDistance = loopDistance,
                    onSpinSettings = onSpinSettings,
                    onOpenRoutes = onOpenRoutes.takeIf { landscape },
                    onOpenSocial = onOpenSocial.takeIf { landscape },
                )
                if (!landscape) Row(
                    Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    DestinationCard(
                        icon = Icons.Outlined.Route,
                        label = stringResource(R.string.home_routes),
                        onClick = onOpenRoutes,
                        modifier = Modifier.weight(1f),
                    )
                    DestinationCard(
                        icon = Icons.Outlined.Diversity3,
                        label = stringResource(R.string.home_social),
                        onClick = onOpenSocial,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** [onExpand] null (the ride sheets, `RideSheet.kt`, which draw the same bar
 *  when open): pure decoration, with cleared semantics so a screen reader
 *  isn't offered a handle that moves nothing — the card around it is the
 *  control there.
 *
 *  [onExpand] non-null (the home sheet, resting at its one height): a swipe up
 *  past [SHEET_SWIPE_THRESHOLD] opens the spin sheet, same as tapping the
 *  Spin chip (#205) — a bare drag-handle bar is the gesture riders try first,
 *  and before this it did nothing. */
@Composable
internal fun DragHandle(onExpand: (() -> Unit)? = null) {
    val density = LocalDensity.current
    // rememberUpdatedState rather than keying pointerInput on onExpand itself:
    // the lambda's identity changes on every recomposition (it's not a stable
    // reference), and keying on it would restart - and drop - the gesture
    // detector mid-drag any time the sheet recomposes.
    val currentOnExpand by rememberUpdatedState(onExpand)
    // Read here: the semantics block below is not a composable scope.
    val collapsedDescription = stringResource(R.string.home_spin_collapsed)
    val expandLabel = stringResource(R.string.home_expand)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 12.dp)
            .then(
                if (onExpand != null) {
                    var dragged by remember { mutableFloatStateOf(0f) }
                    Modifier
                        .clickable(onClick = onExpand)
                        .pointerInput(Unit) {
                            val thresholdPx = with(density) { SHEET_SWIPE_THRESHOLD.toPx() }
                            detectVerticalDragGestures(
                                // Both ends reset the accumulator, not just
                                // onDragEnd: a gesture the system takes away
                                // mid-drag (a scroll claiming the pointer, the
                                // sheet recomposing under it) never reaches
                                // onDragEnd, and a leftover travel would then
                                // let the *next* short drag cross the
                                // threshold on the previous one's distance.
                                onDragStart = { dragged = 0f },
                                onDragEnd = {
                                    if (dragged <= -thresholdPx) currentOnExpand?.invoke()
                                    dragged = 0f
                                },
                                onDragCancel = { dragged = 0f },
                            ) { change, dragAmount ->
                                change.consume()
                                dragged += dragAmount
                            }
                        }
                        .semantics {
                            contentDescription = collapsedDescription
                            customActions = listOf(
                                CustomAccessibilityAction(expandLabel) { currentOnExpand?.invoke(); true },
                            )
                        }
                } else {
                    Modifier.clearAndSetSemantics { }
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(36.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)),
        )
    }
}

/**
 * One-tap a saved place, or open the spin settings.
 *
 * [places] is what [homeShortcutPlaces] selected — Home, Work and the rider's
 * favourites, in that order — not the whole store the map's chips used to
 * render. Chips are as wide as their names and the places scroll, so Spin stays
 * on screen however many there are (#1153).
 *
 * The Spin chip wears the spin sheet's die and is filled, as an action rather
 * than a selected filter. It does not show the travel mode: the sheet it opens
 * does (owner decision on #1153).
 *
 * In landscape the chips shrink: Spin, Home and Work are glyphs alone, see
 * [LANDSCAPE_MAX_PLACES] for the width that leaves. The words move to the
 * glyph's content description, so a screen reader still hears them.
 */
@Composable
private fun ShortcutChipRow(
    places: List<SavedPlace>,
    onPick: (SavedPlace) -> Unit,
    loopDistance: String?,
    onSpinSettings: () -> Unit,
    onOpenRoutes: (() -> Unit)?,
    onOpenSocial: (() -> Unit)?,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(CHIP_GAP),
    ) {
        val landscape = isLandscape()
        // The places give way rather than push: they scroll inside whatever
        // the Spin chip after them leaves, so Spin is on screen however many
        // favourites the rider has and however long a saved name is.
        if (places.isNotEmpty()) {
            Row(
                Modifier
                    .weight(1f, fill = false)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(CHIP_GAP),
            ) {
                places.forEach { p -> PlaceChip(p, compact = landscape, onPick) }
            }
        }
        // The dice moved into the spin sheet with the dock, so this is now the
        // only way to reach it — and, with it, the only way to roll a spin.
        // A loop still on the map (the sheet was folded away to see it)
        // says so here: this chip is the way back to its Re-spin and Go.
        val spinLabel = stringResource(R.string.home_spin) + (loopDistance?.let { " · $it" } ?: "")
        AssistChip(
            onClick = onSpinSettings,
            label = {
                if (landscape) {
                    Icon(Icons.Rounded.Casino, contentDescription = spinLabel, Modifier.size(18.dp))
                } else {
                    Text(spinLabel, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            },
            leadingIcon = if (landscape) {
                null
            } else {
                { Icon(Icons.Rounded.Casino, contentDescription = null, Modifier.size(18.dp)) }
            },
            colors = AssistChipDefaults.assistChipColors(
                containerColor = MaterialTheme.colorScheme.primary,
                labelColor = MaterialTheme.colorScheme.onPrimary,
                leadingIconContentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            border = null,
        )
        onOpenRoutes?.let { GlyphChip(Icons.Outlined.Route, stringResource(R.string.home_routes), it) }
        onOpenSocial?.let { GlyphChip(Icons.Outlined.Diversity3, stringResource(R.string.home_social), it) }
    }
}

/**
 * How many saved places the landscape row shows (#738). The landscape sheet is
 * `LANDSCAPE_HOME_SHEET_WIDTH` (`MapBottom.kt`), 336 dp, less 2 × 16 dp of sheet
 * padding: 304 dp for the row. An `AssistChip` spends 32 dp on padding (8 dp
 * each side for the chip and again for its label, material3 1.4.0 `Chip.kt`),
 * so a glyph-only chip is 50 dp. The widest pair is two named favourites:
 *
 * ```
 *  50  Spin             glyph, no label
 *  50  Routes           glyph
 *  50  Social           glyph
 *  60  a favourite      capped at LANDSCAPE_PLACE_MAX_WIDTH
 *  60  a favourite
 *  24  four CHIP_GAP (6 dp) gaps
 * ---
 * 294, inside 304.
 * ```
 *
 * Home and Work are 50 each, so any other pair is narrower. A third place
 * cannot fit, and the scroll that carries it in portrait left a chip cut
 * through at the row's edge — what #738 reported.
 */
private const val LANDSCAPE_MAX_PLACES = 2

/** A [DestinationCard] squeezed to a glyph-only chip, for the landscape row. */
@Composable
private fun GlyphChip(icon: ImageVector, label: String, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Icon(icon, contentDescription = label, Modifier.size(18.dp)) },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        ),
    )
}

/** A favourite's cap in the landscape row, from [LANDSCAPE_MAX_PLACES]' sum. */
private val LANDSCAPE_PLACE_MAX_WIDTH = 60.dp

/** Between chips. 6 rather than M3's 8 so Home, Work, a two-word favourite and
 *  Spin share one row on a 411 dp wide phone. */
private val CHIP_GAP = 6.dp

/** A saved place's chip: its name, led by the house or briefcase for the
 *  rider's Home and Work.
 *
 *  [compact] is the landscape row, which has no width to spare: Home and Work
 *  are the glyph alone, their name moving to its content description, and
 *  other names ellipsize at [LANDSCAPE_PLACE_MAX_WIDTH]. */
@Composable
private fun PlaceChip(place: SavedPlace, compact: Boolean, onPick: (SavedPlace) -> Unit) {
    val glyph = when (place.kind) {
        SavedPlaceKind.HOME -> Icons.Outlined.Home
        SavedPlaceKind.WORK -> Icons.Outlined.Work
        else -> null
    }
    val glyphOnly = compact && glyph != null
    AssistChip(
        onClick = { onPick(place) },
        modifier = if (compact) Modifier.widthIn(max = LANDSCAPE_PLACE_MAX_WIDTH) else Modifier,
        label = {
            if (glyphOnly) {
                Icon(checkNotNull(glyph), contentDescription = place.name, Modifier.size(18.dp))
            } else {
                Text(place.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        leadingIcon = glyph?.takeUnless { compact }?.let {
            { Icon(it, contentDescription = null, Modifier.size(18.dp)) }
        },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        ),
    )
}

/** One of the two cards along the bottom of the sheet. Convoys is deliberately
 *  absent: there is no convoy destination to open, and the prototype's badge
 *  colour is not in this theme. */
@Composable
private fun DestinationCard(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

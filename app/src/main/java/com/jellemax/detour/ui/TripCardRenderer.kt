package com.jellemax.detour.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.Html
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.CardData
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RouteColors
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.Trip
import com.jellemax.detour.data.TripCardFile
import com.jellemax.detour.data.TripCardGeometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshot
import org.maplibre.android.snapshotter.MapSnapshotter
import java.io.IOException

/** The card's fixed pixel size — see the design spec's "one 1080x1350 portrait
 *  card covers most social targets". Independent of the device's own density:
 *  the card is a fixed-size export, not a screen layout. */
private const val CARD_WIDTH_PX = 1080
private const val CARD_HEIGHT_PX = 1350

/** The card's alternate visual layouts. [label] is what the picker in
 *  [TripCardShareDialog] shows — kept on the enum rather than derived from
 *  `.name` so it can read as a proper word without a `.lowercase()` dance. */
enum class CardLayout(@StringRes val label: Int) {
    STANDARD(R.string.card_layout_standard),
    MINIMAL(R.string.card_layout_minimal),
    POSTER(R.string.card_layout_poster),
}

data class TripCardMapSnapshot(val image: ImageBitmap, val raw: MapSnapshot)

private fun plainAttribution(snapshot: MapSnapshot): String = snapshot.attributions.joinToString(" · ") {
    Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().trim()
}


private val MAP_FILTER_LIGHT = ColorFilter.colorMatrix(
    ColorMatrix().apply { setToSaturation(0.68f) },
)
private val MAP_FILTER_DARK = ColorFilter.colorMatrix(
    ColorMatrix().apply { setToSaturation(0.5f) },
)

/**
 * The map panel behind a trip card. `null` while the snapshotter is still
 * working, a failure once it has given up — a plain nullable collapsed those
 * two into one blank preview, which is how a dead Share button ended up with
 * nothing on screen to explain it.
 */
@Composable
fun rememberTripCardMapSnapshot(
    cardData: CardData,
    dark: Boolean,
    widthPx: Int,
    heightPx: Int,
): State<Result<TripCardMapSnapshot>?> {
    val context = LocalContext.current
    val state = remember(cardData, dark, widthPx, heightPx) {
        mutableStateOf<Result<TripCardMapSnapshot>?>(null)
    }

    DisposableEffect(cardData, dark, widthPx, heightPx) {
        val points = cardData.trimmedLatLon
        if (points.isEmpty()) return@DisposableEffect onDispose {}

        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val minLon = points.minOf { it.lon }
        val maxLon = points.maxOf { it.lon }
        val latSpan = (maxLat - minLat).coerceAtLeast(0.0005)
        val lonSpan = (maxLon - minLon).coerceAtLeast(0.0005)
        val bounds = LatLngBounds.Builder()
            .include(LatLng(maxLat + latSpan * 0.2, maxLon + lonSpan * 0.2))
            .include(LatLng(minLat - latSpan * 0.2, minLon - lonSpan * 0.2))
            .build()
        val style = Style.Builder().fromUri(openFreeMapStyleUrl(dark))
        val options = MapSnapshotter.Options(widthPx, heightPx)
            .withStyleBuilder(style)
            .withRegion(bounds)
            .withPixelRatio(1f)
            .withLogo(false)
        val snapshotter = MapSnapshotter(context, options)
        snapshotter.start(
            { snapshot ->
                state.value = Result.success(
                    TripCardMapSnapshot(snapshot.bitmap.asImageBitmap(), snapshot),
                )
            },
            { message -> state.value = Result.failure(IOException(message.orEmpty())) },
        )
        onDispose { snapshotter.cancel() }
    }

    return state
}

/**
 * Renders [cardData] offscreen and returns the captured bitmap once ready.
 * `null` on the first frame (nothing captured yet), a failure once the map
 * behind the card could not be drawn — callers gate the actual share on a
 * success and have something to say for the other two.
 */
@Composable
fun rememberTripCardBitmap(
    cardData: CardData,
    routeColorHex: String,
    dark: Boolean,
    trimmed: Boolean,
    layout: CardLayout,
): State<Result<ImageBitmap>?> {
    val (mapWidthPx, mapHeightPx) = when (layout) {
        CardLayout.STANDARD -> (CARD_WIDTH_PX - 96) to 700
        CardLayout.MINIMAL -> CARD_WIDTH_PX to CARD_HEIGHT_PX
        CardLayout.POSTER -> (CARD_WIDTH_PX - 80) to 900
    }
    val mapResult = rememberTripCardMapSnapshot(
        cardData = cardData,
        dark = dark,
        widthPx = mapWidthPx,
        heightPx = mapHeightPx,
    ).value
    val mapSnapshot = mapResult?.getOrNull()
    val needsMap = cardData.trimmedLatLon.isNotEmpty()
    val bitmapState = remember(cardData, routeColorHex, dark, trimmed, layout) {
        mutableStateOf<Result<ImageBitmap>?>(null)
    }
    val graphicsLayer = rememberGraphicsLayer()
    val density = Density(density = 1f) // 1px == 1px: the card is exported at a fixed pixel size.

    // Zero-size, clipped parent: the child below is still placed and drawn
    // (which is what lets graphicsLayer.record capture it) but nothing of it
    // is visible on screen, since the parent clips to an empty box.
    //
    // CompositionLocalProvider(LocalDensity provides density) below is what
    // actually makes the export density-independent: a Dp value doesn't
    // carry the density it was computed with, so the with(density){...toDp()}
    // conversions above would otherwise be resolved against the real
    // LocalDensity.current (the device's own screen density) once measured
    // — silently exporting a 3x/2x-scaled bitmap on a real phone instead of
    // the fixed 1080x1350px card this whole function promises. Installing
    // `density` as the ambient LocalDensity for this subtree makes both the
    // Dp *computation* and its later *measurement* use the same density=1f,
    // so 1dp really does measure out to 1px here.
    CompositionLocalProvider(LocalDensity provides density) {
        Box(Modifier.size(0.dp).clipToBounds()) {
            Box(
                Modifier
                    // requiredSize, not size: the outer Box above forces this
                    // subtree's *incoming* constraints to a fixed 0x0 (that's how
                    // it reports zero footprint to its own parent). A plain
                    // size() coerces its target into whatever incoming range it's
                    // given, which would collapse this box to 0x0 right along
                    // with its parent. requiredSize() ignores the incoming
                    // constraints and forces the real 1080x1350 card size on the
                    // content below regardless — the overflow beyond the outer
                    // Box's 0x0 bounds is exactly what clipToBounds() above hides
                    // from the real screen, while the graphicsLayer capture below
                    // (which runs in this box's own draw phase, before that outer
                    // clip is applied) still sees the full-size content.
                    .requiredSize(with(density) { CARD_WIDTH_PX.toDp() }, with(density) { CARD_HEIGHT_PX.toDp() })
                    .drawWithContent {
                        graphicsLayer.record { this@drawWithContent.drawContent() }
                        drawLayer(graphicsLayer)
                    },
            ) {
                TripCardContent(cardData, routeColorHex, dark, trimmed, layout, mapSnapshot)
            }
        }
    }

    LaunchedEffect(cardData, routeColorHex, dark, trimmed, layout, mapResult) {
        bitmapState.value = null
        if (needsMap) {
            // The map is most of the card, so a snapshot that failed fails the
            // card too — rendering the leftover frame would export a blank
            // panel and call it a trip card.
            val failure = mapResult?.exceptionOrNull()
            if (failure != null) {
                bitmapState.value = Result.failure(failure)
                return@LaunchedEffect
            }
            if (mapSnapshot == null) return@LaunchedEffect
        }

        // The draw phase above needs at least one composition/layout/draw
        // pass to have run before the layer holds anything; a single
        // withFrameNanos wait is enough since the Box is already in the tree.
        androidx.compose.runtime.withFrameNanos { }
        bitmapState.value = Result.success(graphicsLayer.toImageBitmap())
    }

    return bitmapState
}

/**
 * The entire "Share trip card" flow: layout/theme pick, live preview, trim
 * toggle, render, write, launch the share intent. [points] is null while the
 * caller is still loading the trace (HistoryScreen's row menu only holds a
 * capped thumbnail, so it loads the full trace lazily after the dialog
 * opens) — shown as a loading state rather than delaying the dialog's
 * appearance.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripCardShareDialog(trip: Trip, points: List<LatLon>?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fullRoute by remember { mutableStateOf(false) }
    var layout by remember { mutableStateOf(CardLayout.STANDARD) }
    var error by remember { mutableStateOf<String?>(null) }
    val routeColor by Settings.routeColor.collectAsStateWithLifecycle()
    // isAppDarkTheme (Theme.kt, same package) resolves the app's own Theme
    // setting (AUTO/LIGHT/DARK/SYSTEM) — not bare isSystemInDarkTheme() —
    // which is what makes the card default to "amber at night, blue at day"
    // matching what TripDetailScreen/MapScreen/etc already show, per the
    // spec. darkOverride lets the picker below flip it for this export only
    // — null means "follow the app", not "light".
    val themePref by Settings.theme.collectAsStateWithLifecycle()
    var darkOverride by remember { mutableStateOf<Boolean?>(null) }
    val dark = darkOverride ?: isAppDarkTheme(themePref)
    val routeColorHex = RouteColors.hex(routeColor, dark)

    val cardData = points?.let { pts ->
        remember(pts, fullRoute) { TripCardGeometry.build(trip, pts, full = fullRoute) }
    }
    val rendered = cardData?.let {
        rememberTripCardBitmap(it, routeColorHex, dark = dark, trimmed = !fullRoute, layout = layout).value
    }
    val bitmap = rendered?.getOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.card_share_title)) },
        text = {
            // verticalScroll: preview + two pickers + the trim checkbox runs
            // taller than a small phone's dialog height allows unclipped.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    points == null -> Text(stringResource(R.string.card_loading_route))
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                    else -> {
                        TripCardPreview(rendered)
                        Spacer(Modifier.height(16.dp))
                        ChoiceRow(
                            options = CardLayout.entries.map { stringResource(it.label) },
                            selectedIndex = CardLayout.entries.indexOf(layout),
                            onSelect = { layout = CardLayout.entries[it] },
                        )
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(
                            options = listOf(
                                stringResource(R.string.card_theme_light),
                                stringResource(R.string.card_theme_dark),
                            ),
                            selectedIndex = if (dark) 1 else 0,
                            onSelect = { darkOverride = it == 1 },
                        )
                        Spacer(Modifier.height(8.dp))
                        if (!fullRoute) Text(stringResource(R.string.card_trimmed))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = fullRoute, onCheckedChange = { fullRoute = it })
                            Text(stringResource(R.string.card_include_full_route))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = bitmap != null,
                onClick = {
                    val bmp = bitmap ?: return@TextButton
                    scope.launch {
                        try {
                            val uri = withContext(Dispatchers.IO) {
                                TripCardFile.writeForShare(context, trip, bmp.asAndroidBitmap())
                            }
                            context.startActivity(Intent.createChooser(
                                TripCardFile.shareIntent(uri), context.getString(R.string.card_share_title)))
                            onDismiss()
                        } catch (e: ActivityNotFoundException) {
                            error = context.getString(R.string.card_no_image_app)
                        } catch (e: IOException) {
                            // A write to our own cache, not a picked file: the
                            // likely cause is a full disk, and e.message carries the path.
                            error = context.getString(R.string.card_not_saved)
                        } catch (e: IllegalArgumentException) {
                            // FileProvider.getUriForFile refusing the path.
                            error = context.getString(R.string.card_not_saved)
                        }
                    }
                },
            ) { Text(stringResource(R.string.card_share)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.card_cancel)) } },
    )
}

/**
 * The preview slot: the rendered card, or why it is not there. A failed map
 * snapshot used to leave this blank next to a Share button that stayed
 * greyed out, with nothing on screen saying which of the two had happened.
 */
@Composable
private fun TripCardPreview(rendered: Result<ImageBitmap>?) {
    val bitmap = rendered?.getOrNull()
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = stringResource(R.string.card_preview),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(CARD_WIDTH_PX.toFloat() / CARD_HEIGHT_PX)
                .clip(RoundedCornerShape(12.dp)),
        )
    } else if (rendered?.isFailure == true) {
        Text(
            stringResource(R.string.card_map_failed),
            color = MaterialTheme.colorScheme.error,
        )
    } else {
        Text(stringResource(R.string.card_rendering))
    }
}

/** Matches iOS's `#0B1220` dark / white light pair (`TripCardRenderer.swift`),
 *  itself `RouteColors.DRIVEN_TOWARDS_DARK`/`DRIVEN_TOWARDS_LIGHT` — reused
 *  here for consistency rather than inventing a new pair for this screen. */
private val CARD_BACKGROUND_DARK = Color(0xFF0B1220)
private val CARD_BACKGROUND_DARK_BOTTOM = Color(0xFF141E33)
private val CARD_BACKGROUND_LIGHT = Color.White
private val CARD_BACKGROUND_LIGHT_BOTTOM = Color(0xFFF3F4F7)
private val CARD_TEXT_DARK = Color.White
private val CARD_TEXT_LIGHT = Color.Black

@Composable
private fun TripCardContent(
    cardData: CardData,
    routeColorHex: String,
    dark: Boolean,
    trimmed: Boolean,
    layout: CardLayout,
    mapSnapshot: TripCardMapSnapshot?,
) {
    val trip = cardData.trip
    val routeColor = Color(android.graphics.Color.parseColor(routeColorHex))
    val backgroundTop = if (dark) CARD_BACKGROUND_DARK else CARD_BACKGROUND_LIGHT
    val backgroundBottom = if (dark) CARD_BACKGROUND_DARK_BOTTOM else CARD_BACKGROUND_LIGHT_BOTTOM
    val textColor = if (dark) CARD_TEXT_DARK else CARD_TEXT_LIGHT
    val mutedColor = textColor.copy(alpha = 0.6f)
    // Pin the text color explicitly rather than letting Text() inherit
    // ambient LocalContentColor: MainActivity wraps the whole app in a
    // Surface{}, so without this the captured subtree would pick up
    // onSurface (near-white in the app's dark theme) regardless of what
    // background this card itself decided to paint.
    CompositionLocalProvider(LocalContentColor provides textColor) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(backgroundTop, backgroundBottom))),
        ) {
            when (layout) {
                CardLayout.STANDARD -> StandardCardContent(
                    cardData,
                    mapSnapshot,
                    routeColor,
                    backgroundTop,
                    textColor,
                    mutedColor,
                    dark,
                    trimmed,
                )
                CardLayout.MINIMAL -> MinimalCardContent(
                    cardData,
                    mapSnapshot,
                    routeColor,
                    backgroundTop,
                    textColor,
                    mutedColor,
                )
                CardLayout.POSTER -> PosterCardContent(
                    cardData,
                    mapSnapshot,
                    routeColor,
                    backgroundTop,
                    textColor,
                    mutedColor,
                    dark,
                    trimmed,
                )
            }
        }
    }
}

// CardType sizes throughout every layout below, not the bare Material
// type scale: this subtree is pinned to density=1f for a fixed-pixel export
// (see rememberTripCardBitmap), which makes sp resolve 1:1 to px —
// MaterialTheme.typography's values were calibrated for real screen density
// and render far too small on a 1080px-wide image at density 1.

/** Today's default: eyebrow, a route map with room to breathe, a 3-up hero
 *  stat row, a smaller secondary row, and a footer pinned to the bottom via
 *  a fixed map panel sized to stay pixel-aligned with its snapshot. */
@Composable
private fun StandardCardContent(
    cardData: CardData,
    mapSnapshot: TripCardMapSnapshot?,
    routeColor: Color,
    backgroundTop: Color,
    textColor: Color,
    mutedColor: Color,
    dark: Boolean,
    trimmed: Boolean,
) {
    val trip = cardData.trip
    Column(Modifier.fillMaxSize().padding(48.dp)) {
        CardEyebrow(trip, routeColor, mutedColor)
        if (cardData.points.isNotEmpty() && mapSnapshot != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 20.dp, bottom = 28.dp)
                    .height(700.dp)
                    .clip(RoundedCornerShape(28.dp)),
            ) {
                MapSnapshotContent(cardData, mapSnapshot, routeColor, backgroundTop, dark)
            }
        }
        if (trimmed) TrimmedCaption(mutedColor, Modifier.padding(bottom = 20.dp))
        // Hero row: distance / duration / top speed, big and bold — the
        // three numbers someone actually screenshots a ride for.
        Row(Modifier.fillMaxWidth()) {
            HeroStat(
                stringResource(R.string.card_distance),
                formatDistanceKm(trip.distanceMeters),
                mutedColor, Modifier.weight(1f),
            )
            HeroStat(
                stringResource(R.string.card_duration),
                formatDuration(trip.durationMs),
                mutedColor, Modifier.weight(1f),
            )
            HeroStat(
                stringResource(R.string.card_top_speed),
                formatSpeedKmh(trip.topSpeedMps),
                mutedColor, Modifier.weight(1f),
            )
        }
        SecondaryStatsRow(cardData, textColor, mutedColor, Modifier.padding(top = 24.dp))
        CardFooter(
            routeColor,
            textColor,
            modifier = Modifier.padding(top = 28.dp),
            attribution = mapSnapshot?.let { plainAttribution(it.raw) },
        )
    }
}

/** Full-bleed map with the hero stats stacked over a theme-aware gradient
 *  so both light and dark exports remain legible. */
@Composable
private fun MinimalCardContent(
    cardData: CardData,
    mapSnapshot: TripCardMapSnapshot?,
    routeColor: Color,
    backgroundTop: Color,
    textColor: Color,
    mutedColor: Color,
) {
    val trip = cardData.trip
    if (mapSnapshot != null) {
        MapSnapshotContent(
            cardData,
            mapSnapshot,
            routeColor,
            backgroundTop,
            dark = textColor == CARD_TEXT_DARK,
            fullBleed = true,
        )
    }
    Column(Modifier.fillMaxSize().padding(48.dp)) {
        CardEyebrow(trip, routeColor, mutedColor)
        Spacer(Modifier.weight(1f))
        val panelShape = RoundedCornerShape(32.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .background(
                    backgroundTop.copy(alpha = if (textColor == CARD_TEXT_DARK) 0.84f else 0.9f),
                    panelShape,
                )
                .border(1.dp, textColor.copy(alpha = 0.12f), panelShape)
                .padding(horizontal = 32.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            HeroStat(
                stringResource(R.string.card_distance),
                formatDistanceKm(trip.distanceMeters),
                mutedColor, valueStyle = CardType.hero,
            )
            HeroStat(
                stringResource(R.string.card_duration),
                formatDuration(trip.durationMs),
                mutedColor, valueStyle = CardType.hero,
            )
            HeroStat(
                stringResource(R.string.card_top_speed),
                formatSpeedKmh(trip.topSpeedMps),
                mutedColor, valueStyle = CardType.hero,
            )
            SecondaryStatsRow(cardData, textColor, mutedColor, Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.weight(1f))
        CardFooter(
            routeColor,
            textColor,
            modifier = Modifier.padding(bottom = 36.dp),
            attribution = mapSnapshot?.let { plainAttribution(it.raw) },
        )
    }
}

/** Route as the whole card: a large title instead of the muted eyebrow, the
 *  map filling almost everything, and the stats condensed to one line. */
@Composable
private fun PosterCardContent(
    cardData: CardData,
    mapSnapshot: TripCardMapSnapshot?,
    routeColor: Color,
    backgroundTop: Color,
    textColor: Color,
    mutedColor: Color,
    dark: Boolean,
    trimmed: Boolean,
) {
    val trip = cardData.trip
    Column(Modifier.fillMaxSize().padding(40.dp)) {
        Text(
            trip.mode.label + " · " + formatDate(trip.startTimeMs),
            style = cardText(CardType.posterTitle),
            fontWeight = FontWeight.Bold,
            color = textColor,
        )
        if (cardData.points.isNotEmpty() && mapSnapshot != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp)
                    .height(900.dp)
                    .clip(RoundedCornerShape(28.dp)),
            ) {
                MapSnapshotContent(cardData, mapSnapshot, routeColor, backgroundTop, dark)
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (trimmed) TrimmedCaption(mutedColor, Modifier.padding(bottom = 8.dp))
        // One condensed line rather than Standard's hero/secondary split —
        // the route did the talking, these are a caption underneath it.
        val line = listOfNotNull(
            formatDistanceKm(trip.distanceMeters),
            formatDuration(trip.durationMs),
            formatSpeedKmh(trip.topSpeedMps),
        ).joinToString(" · ")
        Text(line, style = cardText(CardType.summary), fontWeight = FontWeight.SemiBold, color = mutedColor)
        CardFooter(
            routeColor,
            textColor,
            modifier = Modifier.padding(top = 24.dp),
            attribution = mapSnapshot?.let { plainAttribution(it.raw) },
        )
    }
}

@Composable
private fun MapSnapshotContent(
    cardData: CardData,
    snapshot: TripCardMapSnapshot,
    routeColor: Color,
    backgroundTop: Color,
    dark: Boolean,
    modifier: Modifier = Modifier,
    fullBleed: Boolean = false,
) {
    Box(modifier.fillMaxSize()) {
        Image(
            bitmap = snapshot.image,
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
            contentScale = ContentScale.FillBounds,
            colorFilter = if (dark) MAP_FILTER_DARK else MAP_FILTER_LIGHT,
        )
        Box(
            Modifier
                .matchParentSize()
                .background(
                    if (dark) Color.Black.copy(alpha = 0.16f)
                    else Color(0xFFEAF0F7).copy(alpha = 0.28f),
                ),
        )
        if (fullBleed) {
            val scrim = if (dark) Color.Black else Color.White
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to scrim.copy(alpha = if (dark) 0.18f else 0.12f),
                            0.34f to Color.Transparent,
                            1.0f to scrim.copy(alpha = if (dark) 0.48f else 0.38f),
                        ),
                    ),
            )
        }
        MapSnapshotRoute(
            cardData,
            snapshot,
            routeColor,
            backgroundTop,
            Modifier.matchParentSize(),
        )
        MapSnapshotDestinationDot(
            cardData,
            snapshot,
            routeColor,
            backgroundTop,
            Modifier.matchParentSize(),
        )
    }
}

@Composable
private fun MapSnapshotRoute(
    cardData: CardData,
    snapshot: TripCardMapSnapshot,
    routeColor: Color,
    casingColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val path = androidx.compose.ui.graphics.Path()
        var start: Offset? = null
        cardData.trimmedLatLon.forEachIndexed { index, point ->
            val pixel = snapshot.raw.pixelForLatLng(LatLng(point.lat, point.lon))
            val offset = Offset(pixel.x, pixel.y)
            if (index == 0) {
                start = offset
                path.moveTo(offset.x, offset.y)
            } else {
                path.lineTo(offset.x, offset.y)
            }
        }
        if (start == null) return@Canvas

        val roundStroke = { width: Float ->
            Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        }
        drawPath(path, routeColor.copy(alpha = 0.24f), style = roundStroke(24f))
        drawPath(path, casingColor.copy(alpha = 0.94f), style = roundStroke(16f))
        drawPath(path, routeColor, style = roundStroke(9f))

        start?.let {
            drawCircle(routeColor.copy(alpha = 0.24f), radius = 18f, center = it)
            drawCircle(casingColor, radius = 10f, center = it)
            drawCircle(routeColor, radius = 6f, center = it)
        }
    }
}

@Composable
private fun MapSnapshotDestinationDot(
    cardData: CardData,
    snapshot: TripCardMapSnapshot,
    routeColor: Color,
    backgroundTop: Color,
    modifier: Modifier = Modifier,
) {
    val destinationLat = cardData.trip.destinationLat
    val destinationLon = cardData.trip.destinationLon
    if (cardData.destination == null || destinationLat == null || destinationLon == null) return

    Canvas(modifier) {
        val pixel = snapshot.raw.pixelForLatLng(LatLng(destinationLat, destinationLon))
        val center = Offset(pixel.x, pixel.y)
        drawCircle(routeColor.copy(alpha = 0.24f), radius = 25f, center = center)
        drawCircle(backgroundTop, radius = 17f, center = center)
        drawCircle(routeColor, radius = 12f, center = center)
        drawCircle(Color.White.copy(alpha = 0.9f), radius = 3.5f, center = center)
    }
}

@Composable
private fun CardEyebrow(trip: Trip, routeColor: Color, mutedColor: Color) {
    // Route-color dot + "Mode · date", small and muted — the hero stat(s)
    // below carry the card's visual weight, so this line only needs to
    // orient the reader, not compete with it.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).background(routeColor, shape = CircleShape))
        Spacer(Modifier.width(12.dp))
        Text(
            trip.mode.label + " · " + formatDate(trip.startTimeMs),
            style = cardText(CardType.eyebrow),
            fontWeight = FontWeight.SemiBold,
            color = mutedColor,
        )
    }
}

@Composable
private fun TrimmedCaption(mutedColor: Color, modifier: Modifier = Modifier) {
    // Design spec: "a small caption under the route" — this is what
    // actually lands in the exported PNG, distinct from the dialog's own
    // (pre-share) caption shown above the picker/checkbox.
    Text(
        stringResource(R.string.card_trimmed),
        style = cardText(CardType.label),
        color = mutedColor,
        modifier = modifier,
    )
}

@Composable
private fun SecondaryStatsRow(cardData: CardData, textColor: Color, mutedColor: Color, modifier: Modifier = Modifier) {
    val secondaryStats = buildList {
        add(R.string.card_avg_speed to formatSpeedKmh(cardData.trip.avgSpeedMps))
        cardData.peakLeanDeg?.let { add(R.string.card_peak_lean to formatLeanAngle(it)) }
        cardData.peakGForce?.let { add(R.string.card_peak_g to formatGForce(it)) }
    }
    Column(modifier) {
        Box(Modifier.fillMaxWidth().padding(bottom = 24.dp).height(1.dp).background(textColor.copy(alpha = 0.12f)))
        Row(horizontalArrangement = Arrangement.spacedBy(40.dp)) {
            secondaryStats.forEach { (label, value) -> SecondaryStat(stringResource(label), value, mutedColor) }
        }
    }
}

@Composable
private fun CardFooter(
    routeColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
    attribution: String? = null,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text("DETOUR", style = cardText(CardType.wordmark), color = textColor.copy(alpha = 0.45f))
            if (!attribution.isNullOrBlank()) {
                Text(attribution, style = cardText(CardType.attribution), color = textColor.copy(alpha = 0.45f))
            }
        }
        Box(Modifier.width(48.dp).height(4.dp).background(routeColor))
    }
}

@Composable
private fun HeroStat(
    label: String,
    value: String,
    mutedColor: Color,
    modifier: Modifier = Modifier,
    valueStyle: TextStyle = CardType.heroDefault,
) {
    Column(modifier) {
        Text(label, style = cardText(CardType.label), fontWeight = FontWeight.SemiBold, color = mutedColor)
        Spacer(Modifier.height(6.dp))
        Text(value, style = cardText(valueStyle), fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SecondaryStat(label: String, value: String, mutedColor: Color) {
    Column {
        Text(label, style = cardText(CardType.smallLabel), fontWeight = FontWeight.SemiBold, color = mutedColor)
        Spacer(Modifier.height(4.dp))
        Text(value, style = cardText(CardType.value), fontWeight = FontWeight.SemiBold)
    }
}

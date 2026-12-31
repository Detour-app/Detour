package com.jellemax.detour.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import com.jellemax.detour.R
import com.jellemax.detour.ble.LeanLoggerRecorder
import com.jellemax.detour.data.Logbook
import com.jellemax.detour.data.TripTitleStore
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.cos
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.data.Gpx
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.MunicipalityStore
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteSpeed
import com.jellemax.detour.data.RouteStore
import com.jellemax.detour.data.SavedSpins
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TraceStore
import com.jellemax.detour.data.Trip
import com.jellemax.detour.data.TripInsights
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

// Least padding around the fitted route. The map is its own hero pane now, with
// nothing drawn over its foot; the value tags widen the sides and top past
// this (routeFitPaddingDp, #1066).
private const val FIT_PADDING_DP = 32

// Share of the screen the map hero takes, sized to the route's own shape
// between these two: a long east-west ride doesn't need a tall map with empty
// bands above and below it. The story and the Deep dive scroll in the rest.
private const val MAP_HERO_MIN_FRACTION = 0.28f
private const val MAP_HERO_MAX_FRACTION = 0.45f

// Replay source/layer/image ids — a second, screen-local pair of sources on
// top of whatever MapOverlays already drew, same "one GeoJSON source per
// overlay kind" convention, just owned here since MapOverlays is off limits.
private const val SRC_REPLAY_TRAVELLED = "mr-replay-travelled"
private const val SRC_REPLAY_MARKER = "mr-replay-marker"
private const val IMG_REPLAY_MARKER = "mr-img-replay-marker"
private const val SRC_HIGHLIGHTS = "mr-highlights"
private const val SRC_BEST_STRETCH = "mr-best-stretch"

// Zoom a tapped highlight is shown at: close enough to see which bend it was.
private const val HIGHLIGHT_FOCUS_ZOOM = 15.0

// Every ride, however long, is normalized to about this many milliseconds of
// playback — a 5-minute trip and a 90-minute trip scrub over roughly the same
// slider length. "Compressed" is taken literally: the base rate is floored at
// 1x real time, so a trip shorter than the target just plays at 1x and
// finishes early rather than being stretched out to fill 30s. The 1x/2x/4x
// picker then multiplies that base rate — doubling steps, like any video
// player's speed control, so "2x" always means "twice whatever speed was
// already showing".
private const val REPLAY_TARGET_MS = 30_000L
private val REPLAY_SPEEDS = intArrayOf(1, 2, 4)

// A warm red reads as a distinct "you are here / already driven" marker
// against the route line MapOverlays draws underneath it, in whichever colour
// the user picked — see RouteColors in :shared.
private const val REPLAY_HIGHLIGHT_COLOR = "#FF5252"

/** Marker position, heading and instantaneous speed at some point into replay. */
private data class ReplaySample(
    val at: LatLon,
    val bearingDeg: Double,
    val speedMps: Double,
    val segmentIndex: Int,
)

/**
 * Cumulative ride-milliseconds at each trace point, strictly increasing. Real
 * GPS traces occasionally carry identical or out-of-order timestamps (a fix
 * reacquiring), so every inter-point gap is floored at 1 ms — replay can then
 * never divide by zero or run backwards. A trace with no usable timestamps at
 * all (the pre-tail format [TraceStore.parsePoints] reads back as -1, see its
 * doc comment) falls back to arbitrary even spacing: the shape of the ride
 * still plays back, just without real timing to compress.
 */
private fun buildReplayTimeline(points: List<TraceStore.TracePoint>): List<Long> {
    if (points.size < 2) return List(points.size) { 0L }
    if (points.any { it.timeMs < 0 }) return points.indices.map { it * 1_000L }
    val out = ArrayList<Long>(points.size)
    var cum = 0L
    out.add(0L)
    for (i in 1 until points.size) {
        cum += (points[i].timeMs - points[i - 1].timeMs).coerceAtLeast(1L)
        out.add(cum)
    }
    return out
}

/** Where the marker sits at [elapsedMs] into the (real, uncompressed) ride,
 *  linearly interpolated between the two trace points [elapsedMs] falls
 *  between. [timeline] is [points]' parallel array from [buildReplayTimeline]. */
private fun sampleReplay(
    points: List<TraceStore.TracePoint>,
    timeline: List<Long>,
    elapsedMs: Double,
): ReplaySample {
    val found = timeline.binarySearch(elapsedMs.toLong())
    val i = (if (found >= 0) found else -found - 2).coerceIn(0, points.size - 2)
    val a = points[i]
    val b = points[i + 1]
    val segMs = (timeline[i + 1] - timeline[i]).coerceAtLeast(1L)
    val t = ((elapsedMs - timeline[i]) / segMs).coerceIn(0.0, 1.0)
    val at = LatLon(a.at.lat + (b.at.lat - a.at.lat) * t, a.at.lon + (b.at.lon - a.at.lon) * t)
    val bearing = RoadRoulette.bearingDeg(a.at, b.at)
    // Speed from the segment's own recorded distance/time, not the stored
    // speedKmh field — replay should read as "what this segment just showed
    // you", not the original sensor sample. Floored at 1s of recorded time so
    // an identical/duplicate timestamp (see buildReplayTimeline) can't turn a
    // near-zero denominator into a nonsense spike; a trace with no usable
    // timestamps at all just reads 0.
    val speedMps = if (a.timeMs >= 0 && b.timeMs >= 0) {
        val seconds = (b.timeMs - a.timeMs).coerceAtLeast(1_000L) / 1000.0
        RoadRoulette.distanceMeters(a.at, b.at) / seconds
    } else 0.0
    return ReplaySample(at, bearing, speedMps, i)
}

/** Small nose-up triangle, rotated per-frame via iconRotate — same technique
 *  MapOverlays uses for the own-position marker (see mr-position in
 *  MapLibreMap.kt). Drawn procedurally rather than shipped as a drawable
 *  resource since this screen is the only place that needs it. */
private fun replayMarkerBitmap(density: Float): Bitmap {
    val size = (26 * density).toInt().coerceAtLeast(8)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val path = Path().apply {
        moveTo(size * 0.5f, 0f)
        lineTo(size * 0.92f, size.toFloat())
        lineTo(size * 0.08f, size.toFloat())
        close()
    }
    canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor(REPLAY_HIGHLIGHT_COLOR)
    })
    canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = size * 0.1f
    })
    return bmp
}

/** Hands one exported track to whichever app the user picks. The read grant is
 *  what makes the content:// Uri usable on the other side — the provider is
 *  not exported, so without it the receiver sees nothing. */
private fun shareGpxIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
    type = "application/gpx+xml"
    putExtra(Intent.EXTRA_STREAM, uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/**
 * Logbook trip detail (#444): the driven route as a map hero with its
 * highlights pinned, the places passed and road mix under it, replay behind a
 * button, and every number in a collapsed Deep dive. [HistoryScreen] only opens this for
 * trips a trace was matched to, so [loadTripTrace] coming back empty is not
 * expected in practice — handled anyway rather than assumed away.
 * [onOpenRoute] opens the saved spin the trip rode, by its route id (#590).
 */
@OptIn(ExperimentalMaterial3Api::class)
// Suppressed rather than baselined: a baseline entry is keyed on the signature.
@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun TripDetailScreen(
    trip: Trip,
    onBack: () -> Unit,
    onOpenRoute: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Loaded off the main thread, same reasoning as HistoryScreen: reading and
    // JSON-parsing the trace store during composition would stall the first
    // frame. Null means "still loading". The timestamps come along because the
    // GPX export needs them; the map only reads the coordinates.
    var trace by remember { mutableStateOf<List<TraceStore.TracePoint>?>(null) }
    // The route's speed steps (#834), worked out with the load (a hop speed per
    // point, then a sort) and set before [trace], so the route effect below
    // never draws a timed trace in ink first. Null: no times to colour by.
    var routeSteps by remember { mutableStateOf<List<Int>?>(null) }
    LaunchedEffect(trip.startTimeMs) {
        val loaded = withContext(Dispatchers.IO) { loadTripPoints(trip) }
        routeSteps = withContext(Dispatchers.Default) { RouteSpeed.buckets(loaded) }
        trace = loaded
    }

    val themePref by Settings.theme.collectAsStateWithLifecycle()
    val darkTheme = isAppDarkTheme(themePref)

    val mapView = remember { MapView(context) }
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var mapOverlays by remember { mutableStateOf<MapOverlays?>(null) }
    // Held separately from mapOverlays: the replay marker/travelled-line
    // sources are this screen's own, not something MapOverlays knows about
    // (see the "Do not modify MapLibreMap.kt" constraint), so they're set up
    // and pushed to directly against the raw Style.
    var mapStyle by remember { mutableStateOf<Style?>(null) }
    // The route's own colours (#834), read here because the style callback
    // below isn't composable; they follow darkTheme, which keys that effect.
    val routeInk = routeInk().toHex()
    val routeCasing = MaterialTheme.colorScheme.surface.toHex()
    val routeDot = MaterialTheme.colorScheme.onSurface.toHex()
    // Which style load is the current one — see the setStyle effect below.
    // Plain holder, not state: nothing recomposes on it.
    val styleGeneration = remember { intArrayOf(0) }

    // MapView lifecycle, same pattern MapScreen uses: the map arrives
    // asynchronously, so effects that touch it guard on `mapLibreMap`.
    DisposableEffect(Unit) {
        mapView.onCreate(null)
        mapView.onStart()
        mapView.onResume()
        mapView.getMapAsync { map ->
            map.uiSettings.isCompassEnabled = false
            map.uiSettings.isLogoEnabled = false
            mapLibreMap = map
        }
        onDispose {
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Rebuild the overlay layers whenever the style (re)loads — on first map
    // arrival, and again if the day/night theme flips while this is open.
    LaunchedEffect(darkTheme, mapLibreMap) {
        val map = mapLibreMap ?: return@LaunchedEffect
        // setStyle tears the current Style down at once, and any getSource on
        // it throws from then on (#551). Retract it before asking for the new
        // one so the highlight and replay writes find null and skip, rather
        // than hitting the dead Style until the callback below replaces it.
        // The AUTO theme can flip on cold open (clock guess, then location),
        // so this is not only a theme change while the screen is open.
        mapStyle = null
        mapOverlays = null
        val generation = ++styleGeneration[0]
        map.setStyle(Style.Builder().fromUri(openFreeMapStyleUrl(darkTheme))) { style ->
            // A superseded load still calls back with a Style the newer
            // setStyle has already invalidated — same guard as RetainedMap.
            if (generation != styleGeneration[0]) return@setStyle
            quietenLogbookMap(darkTheme, style::getLayer)
            mapOverlays = MapOverlays(style, context, darkTheme)
            // The route itself, coloured by speed, over MapOverlays' (empty) one.
            addSpeedRouteLayers(style, casingHex = routeCasing, dotHex = routeDot)
            // Own sources/layers for replay, set up once per style load same as
            // MapOverlays does for its own — added after, so they draw on top of
            // the route MapOverlays.render puts down.
            style.addImage(
                IMG_REPLAY_MARKER,
                replayMarkerBitmap(context.resources.displayMetrics.density),
            )
            // Highlights sit under the replay layers, so the moving marker is
            // never hidden behind a tag it drives past.
            style.addSource(GeoJsonSource(SRC_BEST_STRETCH))
            style.addSource(GeoJsonSource(SRC_HIGHLIGHTS))
            style.addLayer(LineLayer("mr-best-stretch-line", SRC_BEST_STRETCH).withProperties(
                PropertyFactory.lineColor(COLOR_BEST_STRETCH), PropertyFactory.lineWidth(5f),
                PropertyFactory.lineOpacity(0.85f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
            // Value tags (#836): one image per highlight, drawn by the effect
            // that writes this source. Overlap allowed, so a tag never drops
            // out when two highlights sit close; the focused one sorts on top.
            // Stood above the point rather than on it (#1066), so a highlight
            // near the start or end leaves that dot visible.
            style.addLayer(SymbolLayer("mr-highlight-tags", SRC_HIGHLIGHTS).withProperties(
                PropertyFactory.iconImage(Expression.get("icon")),
                PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
                PropertyFactory.iconOffset(arrayOf(0f, -HIGHLIGHT_TAG_LIFT_DP)),
                PropertyFactory.symbolSortKey(Expression.get("sort")),
                PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true)))
            style.addSource(GeoJsonSource(SRC_REPLAY_TRAVELLED))
            style.addSource(GeoJsonSource(SRC_REPLAY_MARKER))
            style.addLayer(LineLayer("mr-replay-travelled-line", SRC_REPLAY_TRAVELLED).withProperties(
                PropertyFactory.lineColor(REPLAY_HIGHLIGHT_COLOR), PropertyFactory.lineWidth(7f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
            style.addLayer(SymbolLayer("mr-replay-marker-icon", SRC_REPLAY_MARKER).withProperties(
                PropertyFactory.iconImage(IMG_REPLAY_MARKER),
                PropertyFactory.iconRotate(Expression.get("bearing")),
                PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true)))
            mapStyle = style
        }
    }

    // Places and boundaries, for the story's "places passed" and the Deep
    // dive's per-event place names. Null until loaded; the story renders
    // without them meanwhile rather than waiting on a walk of every earlier
    // trace point.
    var extras by remember { mutableStateOf<TripDetailExtras?>(null) }
    LaunchedEffect(trace) {
        val loaded = trace ?: return@LaunchedEffect
        extras = withContext(Dispatchers.IO) {
            runCatching {
                val municipalities = MunicipalityStore.load()
                val earlier = TraceStore.loadAllPoints().asSequence().flatten()
                    .filter { it.timeMs in 0 until trip.startTimeMs }.map { it.at }
                TripDetailExtras(municipalities, TripInsights.places(loaded.map { it.at }, municipalities, earlier))
            }.getOrNull()
        }
    }

    // Off the main thread: bestStretch scores a 5 km window every few points,
    // ~100 ms on a 300 km ride — a first-frame stall if run in composition.
    // Empty until computed, which renders the same as "nothing stood out":
    // the section just appears once there is something to list.
    var highlights by remember { mutableStateOf<List<TripHighlight>>(emptyList()) }
    LaunchedEffect(trace) {
        val loaded = trace ?: return@LaunchedEffect
        highlights = withContext(Dispatchers.Default) {
            tripHighlights(context.resources, trip, loaded, TripInsights.bestStretch(loaded))
        }
    }

    // Draw the route and fit the camera once both the trace and the overlays
    // are ready — the trace load and the style load race, so either one
    // arriving last is what should trigger this. Fitted again when the hero
    // pane settles on its size (it shrinks to the route's shape once the trace
    // loads, #1066) and when the highlights arrive, since their tags need room
    // at the sides and top. Tapping a highlight changes neither, so the fitted
    // view holds while its tag is raised.
    val screenDensity = LocalDensity.current
    val fitPaddingPx = with(screenDensity) { FIT_PADDING_DP.dp.roundToPx() }
    var heroSize by remember { mutableStateOf(IntSize.Zero) }
    val widestTagDp = remember(highlights) {
        highlights.filter { it.stretch == null }
            .maxOfOrNull { highlightTagWidthDp(it.value, screenDensity.density) } ?: 0f
    }
    val routeFitPadding = remember(widestTagDp) { routeFitPaddingDp(widestTagDp, FIT_PADDING_DP.toFloat()) }
    LaunchedEffect(trace, mapOverlays, mapStyle, heroSize, routeFitPadding) {
        if (heroSize == IntSize.Zero) return@LaunchedEffect
        val points = trace?.map { it.at } ?: return@LaunchedEffect
        val overlays = mapOverlays ?: return@LaunchedEffect
        val style = mapStyle ?: return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        // This screen draws the route and its end dots itself (setSpeedRoute);
        // MapOverlays only clears its own route and destination layers.
        setSpeedRoute(style, points, routeSteps, inkHex = routeInk)
        overlays.render(
            myLocation = null,
            destination = null,
            routePolyline = emptyList(),
            reachMeters = null,
            directionDeg = null,
            candidates = emptyList(),
            positionMarker = PositionMarker.Hide,
        )
        if (points.isEmpty()) return@LaunchedEffect
        val side = with(screenDensity) { routeFitPadding.sideDp.dp.roundToPx() }
        cameraForPoints(
            map, points, paddingPx = side, leftPaddingPx = side,
            topPaddingPx = with(screenDensity) { routeFitPadding.topDp.dp.roundToPx() },
            bottomPaddingPx = with(screenDensity) { routeFitPadding.bottomDp.dp.roundToPx() },
        )
    }
    var selectedHighlight by remember { mutableStateOf<String?>(null) }
    // Tag images, plain and focused, once per highlight list and style load
    // (a style reload drops its images); a tap only swaps which one is shown.
    LaunchedEffect(highlights, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        val density = context.resources.displayMetrics.density
        for (h in highlights) {
            if (h.stretch != null) continue
            for (focused in listOf(false, true)) {
                style.addImage(
                    highlightTagImageId(h.id, focused), highlightTagBitmap(h.value, h.color, focused, density),
                )
            }
        }
    }
    LaunchedEffect(highlights, selectedHighlight, mapStyle) {
        val style = mapStyle ?: return@LaunchedEffect
        (style.getSource(SRC_HIGHLIGHTS) as? GeoJsonSource)?.setGeoJson(FeatureCollection.fromFeatures(
            highlights.filter { it.stretch == null }.map { h ->
                val focused = h.id == selectedHighlight
                Feature.fromGeometry(Point.fromLngLat(h.at.lon, h.at.lat)).apply {
                    addStringProperty("icon", highlightTagImageId(h.id, focused))
                    addNumberProperty("sort", if (focused) 1 else 0)
                }
            }))
        val stretch = highlights.firstOrNull { it.stretch != null }?.stretch
        (style.getSource(SRC_BEST_STRETCH) as? GeoJsonSource)?.setGeoJson(
            if (stretch == null) FeatureCollection.fromFeatures(emptyList())
            else FeatureCollection.fromFeature(Feature.fromGeometry(
                LineString.fromLngLats(stretch.map { Point.fromLngLat(it.lon, it.lat) }))))
    }

    // Timeline is derived once per trace load; sampling it every frame during
    // playback is cheap (a binary search), so it isn't worth memoizing further.
    val replayTimeline = remember(trace) { trace?.let { buildReplayTimeline(it) } }
    val rideDurationMs = replayTimeline?.lastOrNull() ?: 0L
    // A one- or zero-point trace has nothing to interpolate between; the
    // replay controls simply don't appear for it, same as the map already
    // showing "No route recorded" for an empty one.
    val canReplay = (trace?.size ?: 0) >= 2 && rideDurationMs > 0L

    var replaying by remember { mutableStateOf(false) }
    var rideElapsedMs by remember { mutableDoubleStateOf(0.0) }
    var speedIndex by remember { mutableIntStateOf(0) }
    // Turned off for good the moment the user drags the map — see the touch
    // listener below. Deliberately doesn't turn back on by itself: fighting a
    // gesture the user just made (by snapping back next frame) is worse than
    // leaving the camera exactly where they put it.
    var followCamera by remember { mutableStateOf(true) }
    // Segment last pushed to the travelled-line source, so its (potentially
    // long) polyline is only rewritten when replay crosses into a new segment
    // rather than every frame — see the comment on MapOverlays.setPosition in
    // MapLibreMap.kt for why rewriting a big GeoJSON line at 60fps is the kind
    // of thing that makes a map crawl. The marker itself is one point and gets
    // pushed every frame regardless; that part is cheap.
    // Keyed on the style too, not just the trace: a day/night flip mid-replay
    // rebuilds the sources empty, so the "already pushed this segment" memory
    // has to go with them or the travelled line stays blank until replay
    // happens to cross into the next segment.
    val lastPushedSegment = remember(trace, mapStyle) { intArrayOf(-1) }

    fun pushReplay(points: List<TraceStore.TracePoint>, sample: ReplaySample, moveCamera: Boolean) {
        val style = mapStyle ?: return
        (style.getSource(SRC_REPLAY_MARKER) as? GeoJsonSource)?.setGeoJson(
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(sample.at.lon, sample.at.lat)).apply {
                    addNumberProperty("bearing", sample.bearingDeg)
                }))
        if (sample.segmentIndex != lastPushedSegment[0]) {
            lastPushedSegment[0] = sample.segmentIndex
            (style.getSource(SRC_REPLAY_TRAVELLED) as? GeoJsonSource)?.setGeoJson(
                if (sample.segmentIndex >= 1) FeatureCollection.fromFeature(Feature.fromGeometry(
                    LineString.fromLngLats(points.subList(0, sample.segmentIndex + 1)
                        .map { Point.fromLngLat(it.at.lon, it.at.lat) })))
                else FeatureCollection.fromFeatures(emptyList()))
        }
        if (moveCamera) {
            val map = mapLibreMap ?: return
            setCamera(map, sample.at.lat, sample.at.lon, map.cameraPosition.zoom, map.cameraPosition.bearing.toFloat())
        }
    }

    // The playback clock. Only runs while playing; advancing rideElapsedMs is
    // all it does per frame, then hands the resulting sample to pushReplay —
    // one frame loop driving both the animation and the map writes, same
    // shape as the camera-easing loop in MapScreen. speedIndex is read via
    // rememberUpdatedState so changing the multiplier mid-play doesn't need
    // to restart (and re-key) this effect.
    val speedMultiplier = rememberUpdatedState(REPLAY_SPEEDS[speedIndex])
    val followState = rememberUpdatedState(followCamera)
    LaunchedEffect(replaying, trace, replayTimeline) {
        if (!replaying) return@LaunchedEffect
        val points = trace ?: return@LaunchedEffect
        val timeline = replayTimeline ?: return@LaunchedEffect
        if (points.size < 2 || timeline.last() <= 0L) {
            replaying = false
            return@LaunchedEffect
        }
        val rideDuration = timeline.last().toDouble()
        // See REPLAY_TARGET_MS: never slower than real time, only compressed.
        val baseAdvance = (rideDuration / REPLAY_TARGET_MS).coerceAtLeast(1.0)
        var lastNs = withFrameNanos { it }
        while (true) {
            val ns = withFrameNanos { it }
            // Clamped so a stalled frame doesn't jump the marker miles ahead.
            val dtMs = ((ns - lastNs) / 1_000_000.0).coerceIn(0.0, 100.0)
            lastNs = ns
            rideElapsedMs = (rideElapsedMs + dtMs * baseAdvance * speedMultiplier.value)
                .coerceAtMost(rideDuration)
            pushReplay(points, sampleReplay(points, timeline, rideElapsedMs), moveCamera = followState.value)
            if (rideElapsedMs >= rideDuration) {
                replaying = false
                return@LaunchedEffect
            }
        }
    }

    // Replay sits behind a button (#444): the screen leads with where the ride
    // went, and the scrubber is for the rider who asks for it.
    var replayOpen by remember { mutableStateOf(false) }

    // Scrubbing moves the marker without starting playback — the frame loop
    // above already covers the playing case, so this only needs to act while
    // paused. Nothing until replay is opened: a marker parked on the start
    // would cover the start dot and any tag beside it (#1066).
    // Null while playing so this effect isn't cancelled and relaunched every
    // frame (rideElapsedMs changes 60 times a second) for a coroutine that
    // would immediately bail — the frame loop owns the pushes then.
    val scrubbedTo = if (replaying) null else rideElapsedMs
    LaunchedEffect(scrubbedTo, mapStyle, replayOpen) {
        if (!replayOpen) return@LaunchedEffect
        val elapsed = scrubbedTo ?: return@LaunchedEffect
        val points = trace ?: return@LaunchedEffect
        val timeline = replayTimeline ?: return@LaunchedEffect
        if (points.size < 2) return@LaunchedEffect
        pushReplay(points, sampleReplay(points, timeline, elapsed), moveCamera = false)
    }

    // Park following the instant the map is dragged or pinched — same
    // technique MapScreen uses (a camera-move listener would also fire on the
    // programmatic setCamera calls above and couldn't tell those from the
    // user), just without MapScreen's auto-resume: once the user has taken
    // the camera, replay leaves it alone for the rest of this session.
    DisposableEffect(mapView) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        mapView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_POINTER_DOWN -> followCamera = false
                MotionEvent.ACTION_MOVE ->
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) followCamera = false
            }
            false
        }
        onDispose { mapView.setOnTouchListener(null) }
    }

    // A failed GPX share goes to the app snackbar (§5.4's action bucket).
    val messages = LocalAppMessages.current

    // Disabled until the trace is loaded: a trip with no recorded points has
    // nothing to put in a track or a card. Hoisted above the top bar so both
    // toolbar buttons and the card dialog (rendered below, outside the top
    // bar's own lambda scope) share the one value.
    val points = trace.orEmpty()
    var cardDialogOpen by remember { mutableStateOf(false) }

    val leanOffset by Settings.leanOffsetDeg.collectAsStateWithLifecycle()

    fun focusHighlight(h: TripHighlight) {
        selectedHighlight = h.id
        // Same rule as a drag: once the rider has asked to look somewhere,
        // replay stops steering the camera.
        followCamera = false
        val map = mapLibreMap ?: return
        val stretch = h.stretch
        if (stretch != null) cameraForPoints(map, stretch, fitPaddingPx)
        else setCamera(map, h.at.lat, h.at.lon, HIGHLIGHT_FOCUS_ZOOM, map.cameraPosition.bearing.toFloat())
    }

    // The rider's own title if they renamed the ride in the Logbook.
    val editedTitle by produceState<String?>(null, trip.startTimeMs) {
        value = withContext(Dispatchers.IO) { runCatching { TripTitleStore.load()[trip.startTimeMs] }.getOrNull() }
    }
    val configuration = LocalConfiguration.current
    val heroFraction = remember(trace, configuration, routeFitPadding) {
        heroFraction(trace?.map { it.at }, configuration.screenWidthDp, configuration.screenHeightDp, routeFitPadding)
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            // No title up here: the ride's own title leads the story under
            // the map, where it has room to wrap.
            SubScreenTopBar("", onBack, scrollBehavior) {
                IconButton(enabled = points.isNotEmpty(), onClick = { cardDialogOpen = true }) {
                    Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.trip_share_card))
                }
                // Checked once per trip opened: the file is final once the trip is in the Logbook.
                val leanLoggerShare = remember(trip.startTimeMs) {
                    LeanLoggerRecorder.shareIntent(context, trip.startTimeMs)
                }
                TripOverflowMenu(enabled = points.isNotEmpty(), onExportLeanLogger = leanLoggerShare?.let {
                    {
                        val title = context.getString(R.string.trip_export_leanlogger)
                        context.startActivity(Intent.createChooser(it, title))
                    }
                }, onExportGpx = {
                    scope.launch {
                        val failure = try {
                            val uri = withContext(Dispatchers.IO) { Gpx.writeForShare(context, trip, points) }
                            context.startActivity(
                                Intent.createChooser(shareGpxIntent(uri), context.getString(R.string.trip_export_gpx)),
                            )
                            null
                        } catch (e: ActivityNotFoundException) {
                            context.getString(R.string.trip_no_gpx_app)
                        } catch (e: IOException) {
                            // Not fileFailureText: nothing was picked — the
                            // write is to our own cache, so the likely cause
                            // is a full disk, and e.message carries the path.
                            context.getString(R.string.trip_gpx_not_saved)
                        } catch (e: IllegalArgumentException) {
                            // FileProvider.getUriForFile refusing the path.
                            context.getString(R.string.trip_gpx_not_saved)
                        }
                        // No Retry: the same write to a full disk fails the same way (§5.4).
                        failure?.let { messages.showError(it) }
                    }
                })
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(heroFraction).onSizeChanged { heroSize = it }) {
                AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
                val loaded = trace
                when {
                    loaded == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    loaded.isEmpty() -> Text(
                        stringResource(R.string.trip_no_route),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    else -> {}
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TripStoryHeader(trip, editedTitle, extras)
                RiddenSpinLink(trip, onOpenRoute)
                if (canReplay) {
                    if (!replayOpen) {
                        FilledTonalButton(onClick = {
                            replayOpen = true
                            replaying = true
                        }) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Text(stringResource(R.string.trip_replay), Modifier.padding(start = 8.dp))
                        }
                    } else {
                        Column {
                            val replaySample = if (rideElapsedMs <= 0.0) null
                            else sampleReplay(trace!!, replayTimeline!!, rideElapsedMs)
                            Text(
                                replaySample?.let {
                                    stringResource(
                                        R.string.trip_replay_elapsed,
                                        formatSpeedKmh(it.speedMps), formatDuration(rideElapsedMs.toLong()),
                                    )
                                } ?: stringResource(R.string.trip_replay_start),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Slider(
                                value = (rideElapsedMs / rideDurationMs.toDouble()).toFloat().coerceIn(0f, 1f),
                                onValueChange = { frac ->
                                    // A drag on the scrubber is the user placing the marker
                                    // themselves — let go of playback rather than fight it for
                                    // the same rideElapsedMs value.
                                    replaying = false
                                    rideElapsedMs = (frac.toDouble() * rideDurationMs)
                                        .coerceIn(0.0, rideDurationMs.toDouble())
                                },
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                IconButton(onClick = {
                                    // Replaying again after it ran to the end starts over
                                    // rather than doing nothing at 100%.
                                    if (!replaying && rideElapsedMs >= rideDurationMs) rideElapsedMs = 0.0
                                    replaying = !replaying
                                }) {
                                    Icon(
                                        if (replaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                        contentDescription = stringResource(
                                            if (replaying) R.string.trip_pause_replay else R.string.trip_play_replay,
                                        ),
                                    )
                                }
                                Text(
                                    "${formatDuration(rideElapsedMs.toLong())} / ${formatDuration(rideDurationMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { speedIndex = (speedIndex + 1) % REPLAY_SPEEDS.size }) {
                                    Text("${REPLAY_SPEEDS[speedIndex]}×")
                                }
                            }
                        }
                    }
                }
                if (highlights.isNotEmpty()) {
                    Text(stringResource(R.string.trip_highlights), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
                    for (h in highlights) {
                        HighlightRow(h, selected = h.id == selectedHighlight, onClick = { focusHighlight(h) })
                    }
                }
                if (points.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(top = 8.dp))
                    TripDeepDive(trip, points, extras, leanOffset)
                }
            }
        }
    }

    if (cardDialogOpen) {
        TripCardShareDialog(trip, points.map { it.at }, onDismiss = { cardDialogOpen = false })
    }
}

/** The ride's title — the same one the Logbook shows — then one line of
 *  when, how far and on what roads, then the towns it passed.
 *  The generated title names places, so it waits for them rather than
 *  flashing a placeless one first. */
@Composable
private fun TripStoryHeader(trip: Trip, editedTitle: String?, extras: TripDetailExtras?) {
    val title = editedTitle ?: extras?.let { Logbook.title(trip, it.places, null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(
            listOfNotNull(
                trip.mode.label,
                "${storyDateFormat.format(trip.startTimeMs)}–${formatTimeOfDay(trip.endTimeMs)}",
                formatDistanceKm(trip.distanceMeters),
                formatDurationHistory(trip.durationMs),
                TripInsights.roadMixWords(trip.drivingStats.roadTypeMeters),
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        extras?.places?.takeIf { it.isNotEmpty() }?.let { PlaceLine(it, max = Int.MAX_VALUE, maxLines = Int.MAX_VALUE) }
    }
}

/** A link to the saved spin this trip rode (#590); nothing when it rode none
 *  or the spin has since been deleted, so the trip never shows a dead link. */
@Composable
private fun RiddenSpinLink(trip: Trip, onOpenRoute: (Long) -> Unit) {
    if (trip.spinRouteId == null) return
    // ensureLoaded reads routes.json on a cold start straight into this screen.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { RouteStore.ensureLoaded() } }
    val routes by RouteStore.routes.collectAsStateWithLifecycle()
    val spin = SavedSpins.riddenBy(trip, routes) ?: return
    TextButton(onClick = { onOpenRoute(spin.id) }) {
        Text(stringResource(R.string.trip_ridden_spin, spin.name))
    }
}

private val storyDateFormat = SimpleDateFormat("EEE d MMM · HH:mm", Locale.getDefault())

/** GPX export lives here: it's for the rider moving a track into another
 *  app, not the everyday share, which is the card. */
@Composable
private fun TripOverflowMenu(enabled: Boolean, onExportLeanLogger: (() -> Unit)?, onExportGpx: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(enabled = enabled, onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.trip_more_options))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.trip_export_gpx)) }, onClick = {
                open = false
                onExportGpx()
            })
            // Only for a trip recorded with a LeanLogger sensor connected.
            if (onExportLeanLogger != null) {
                DropdownMenuItem(text = { Text(stringResource(R.string.trip_export_leanlogger)) }, onClick = {
                    open = false
                    onExportLeanLogger()
                })
            }
        }
    }
}

/**
 * How much of the screen the map should take for [points]: the route's own
 * height-to-width on the map (Mercator shrinks a degree of longitude by
 * cos(latitude)), at the screen's width less the side [padding], plus the top
 * and bottom [padding] — clamped so a
 * north-south ride doesn't take the whole screen and a flat one keeps a map.
 * The maximum while the trace is still loading.
 */
private fun heroFraction(points: List<LatLon>?, widthDp: Int, heightDp: Int, padding: RouteFitPadding): Float {
    if (points.isNullOrEmpty() || heightDp <= 0) return MAP_HERO_MAX_FRACTION
    val latSpan = points.maxOf { it.lat } - points.minOf { it.lat }
    val midLat = Math.toRadians((points.maxOf { it.lat } + points.minOf { it.lat }) / 2)
    val lonSpan = (points.maxOf { it.lon } - points.minOf { it.lon }) * cos(midLat)
    val aspect = if (lonSpan > 1e-9) latSpan / lonSpan else 1.0
    val wanted = (widthDp - 2 * padding.sideDp) * aspect + padding.topDp + padding.bottomDp
    return (wanted / heightDp).toFloat().coerceIn(MAP_HERO_MIN_FRACTION, MAP_HERO_MAX_FRACTION)
}

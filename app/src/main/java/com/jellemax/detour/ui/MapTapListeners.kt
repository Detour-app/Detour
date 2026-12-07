package com.jellemax.detour.ui

import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.jellemax.detour.R
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.data.RouteCandidate
import com.jellemax.detour.drive.GroupSpin
import com.jellemax.detour.net.ConvoyLiveClient
import org.maplibre.android.maps.MapLibreMap

/**
 * MapScreen's map listeners: fog redraw on camera move/idle, long-press to
 * drop a pin, and the tap that opens a rider card or picks a spin candidate.
 * [visibleCandidates], [spinOffer] and [onChoose] are plain values here, so the
 * once-registered listeners read each through a `rememberUpdatedState` ref
 * rather than capturing the first composition's copy. `choose` is a delegate
 * over [onChoose] so the click body reads exactly as it did in MapScreen.
 */
@Composable
internal fun MapTapListeners(
    s: MapScreenState,
    retained: RetainedMap,
    visibleCandidates: List<RouteCandidate>,
    spinOffer: GroupSpin?,
    onChoose: (RouteCandidate) -> Unit,
) {
    val mapLibreMap = retained.map
    val fogView = retained.fogView
    val context = LocalContext.current
    val choose by rememberUpdatedState(onChoose)

    // Long-press drops a destination pin; a tap on a candidate dot commits to it
    // (or, mid convoy-vote, casts a vote instead - see spinOfferRef below).
    // Registered once the map is ready; the listeners read live state via refs.
    val candidatesRef = rememberUpdatedState(visibleCandidates)
    val spinOfferRef = rememberUpdatedState(spinOffer)
    val navigatingRef = rememberUpdatedState(s.navigating)
    // A DisposableEffect, not a LaunchedEffect, and that is load-bearing now the
    // map outlives this composition. Before RetainedMap, `mapLibreMap` went
    // null -> map exactly once per Activity, so registering without removing was
    // safe (the hazards skill's §2b). Now every return to the map composes
    // against an already-non-null map and re-runs this — so each of the four
    // has to come back off, or a rider who visits the Hub three times gets
    // sixteen listeners and the fog invalidates four times per camera move.
    // The remove-what-you-added shape is FogView.map's setter, in FogView.kt.
    DisposableEffect(mapLibreMap) {
        val map = mapLibreMap ?: return@DisposableEffect onDispose { }
        // The fog is screen-space, projected through the map — redraw it on every
        // camera change so a manual pan/pinch keeps it glued to the map, not just
        // while the follow loop is running.
        val onCameraMove = MapLibreMap.OnCameraMoveListener { fogView.invalidate() }
        val onCameraIdle = MapLibreMap.OnCameraIdleListener { fogView.invalidate() }
        // Touching the map dismisses the search island — its outside-tap
        // dismissal.
        val onLongClick = MapLibreMap.OnMapLongClickListener { ll ->
            s.searchOpen = false
            if (navigatingRef.value) return@OnMapLongClickListener false
            s.destination = LatLon(ll.latitude, ll.longitude)
            s.destinationName = context.getString(R.string.map_dropped_pin)
            s.route = null
            true
        }
        val onClick = MapLibreMap.OnMapClickListener { ll ->
            s.searchOpen = false
            val p = map.projection.toScreenLocation(ll)
            // A tap on a convoy peer or circle member opens its rider card
            // (#156). Queried first, and with a gloved-thumb box around the
            // finger rather than the icon's own pixels — 28 dp each way.
            val riderHalf = 28f * context.resources.displayMetrics.density
            val hitRider = map.queryRenderedFeatures(
                RectF(p.x - riderHalf, p.y - riderHalf, p.x + riderHalf, p.y + riderHalf),
                LAYER_FRIENDS, LAYER_CIRCLE_MEMBERS,
            ).firstOrNull()?.getStringProperty("rider")
            if (hitRider != null) {
                s.tappedRider = RiderId(hitRider)
                return@OnMapClickListener true
            }
            // Empty map with the card open: the tap just dismisses it.
            if (s.tappedRider != null) {
                s.tappedRider = null
                return@OnMapClickListener true
            }
            val tap = RectF(p.x - 22f, p.y - 22f, p.x + 22f, p.y + 22f)
            val idx = map.queryRenderedFeatures(tap, LAYER_CANDIDATES)
                .firstOrNull()?.getNumberProperty("index")?.toInt()
            val cs = candidatesRef.value
            if (idx == null || idx >= cs.size) return@OnMapClickListener false
            if (spinOfferRef.value != null) ConvoyLiveClient.sendSpinVote(idx) else choose(cs[idx])
            true
        }
        map.addOnCameraMoveListener(onCameraMove)
        map.addOnCameraIdleListener(onCameraIdle)
        map.addOnMapLongClickListener(onLongClick)
        map.addOnMapClickListener(onClick)
        onDispose {
            map.removeOnCameraMoveListener(onCameraMove)
            map.removeOnCameraIdleListener(onCameraIdle)
            map.removeOnMapLongClickListener(onLongClick)
            map.removeOnMapClickListener(onClick)
        }
    }
}

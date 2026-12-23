package com.jellemax.detour.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.data.RouteCandidate
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.presentation.reachMeters

/**
 * Pushes MapScreen's drawable state to [MapOverlays]: the overlay render, the
 * vehicle icon and the route colour. Every parameter but [retained] feeds a key
 * of the render effect, so a plain value restarts it exactly when the old local
 * did; [retained] supplies `overlays` (a key) and the bearing, read when the
 * effect runs rather than keyed.
 * `mapOverlays` stays declared in MapScreen too, which hands it elsewhere.
 *
 * Seven parameters, at §8.4's limit and one over detekt's bound: each is a
 * render key MapScreen already holds, and bundling them into a holder would
 * only rename the coupling.
 */
@Suppress("LongParameterList")
@Composable
internal fun MapOverlayRender(
    s: MapScreenState,
    retained: RetainedMap,
    radiusKm: Float,
    mode: TravelMode,
    directionDeg: Float?,
    visibleCandidates: List<RouteCandidate>,
    timedLoopMinutes: Float?,
) {
    val mapOverlays = retained.overlays
    val mapIcon by Settings.mapIcon.collectAsStateWithLifecycle()
    val routeColor by Settings.routeColor.collectAsStateWithLifecycle()

    // Push overlay state to the map whenever anything drawable changes. The
    // layers are created once per style; here we only swap their GeoJSON data.
    LaunchedEffect(mapOverlays, s.myLocation, s.destination, s.route, radiusKm, mode,
        directionDeg, s.navigating, visibleCandidates, timedLoopMinutes, s.turnaround) {
        val overlays = mapOverlays ?: return@LaunchedEffect
        overlays.render(
            myLocation = s.myLocation,
            destination = s.destination ?: s.turnaround, // #889: a "Loop via here" loop keeps its pin
            routePolyline = s.route?.polyline,
            reachMeters = reachMeters(
                hasLocation = s.myLocation != null,
                navigating = s.navigating,
                hasDestination = s.destination != null,
                roundTrip = mode.roundTrip,
                radiusKm = loopLengthKm(timedLoopMinutes, radiusKm),
            ),
            directionDeg = directionDeg?.toInt(),
            candidates = visibleCandidates.mapIndexed { i, c ->
                CandidatePin(c.destination, CANDIDATE_COLORS[i % CANDIDATE_COLORS.size])
            },
            // The marker loop below owns SRC_POSITION and writes it every frame, so this
            // render must not touch it. Hide would not mean "leave it alone" — it clears
            // the source, and this effect is keyed on myLocation, so the dot would be
            // erased once a second and redrawn by the next frame.
            positionMarker = PositionMarker.CallerDraws,
            // Same bearing the camera is easing towards, which is already held
            // through a stop rather than following the noise below 2 m/s.
            positionBearingDeg = retained.camTargetBearing?.toDouble(),
        )
    }

    // Swapping the vehicle icon only replaces one style image, so it can be its
    // own effect rather than a key on the render above — which would re-push
    // every overlay source to change one bitmap.
    LaunchedEffect(mapOverlays, mapIcon) {
        mapOverlays?.setPositionIcon(mapIcon)
    }

    // Same reasoning for the route colour: two paint properties, no reason to
    // re-serialise the line to change them.
    LaunchedEffect(mapOverlays, routeColor) {
        mapOverlays?.setRouteColor(routeColor)
    }
}

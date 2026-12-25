package com.jellemax.detour.drive

import com.jellemax.detour.data.HighwayClass
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import kotlin.math.roundToInt

/**
 * What the external display's minimap (#1070) needs between fixes: the roads around the rider
 * and the heading to draw them at. Same clock-free `State`/`needsWays`/`fetchStarted`/`withWays`
 * shape as [RoadTypeTracker], whose [RoadTypeTracker.fetchWays] the caller fetches with, passing
 * [FETCH_RADIUS_M]. [Minimap] turns [lines] into the frame.
 */
object MinimapTracker {
    const val FETCH_RADIUS_M = 2500.0

    /** Refetch this far before the fetched square ends: the widest draw radius ([MAX_RADIUS_M])
     *  plus slack for the fetch in flight. With [FETCH_RADIUS_M], about one call per km. */
    const val FETCH_MARGIN_M = 1500.0

    /** Below this a fix's bearing is noise, so the last good heading is kept. */
    private const val HEADING_MIN_MPS = 1.5

    private const val LOOKAHEAD_S = 25
    private const val MIN_RADIUS_M = 300.0
    private const val MAX_RADIUS_M = 1200.0

    data class State(
        val ways: List<RoadTypeTracker.ClassifiedWay> = emptyList(),
        val waysCenter: LatLon? = null,
        val lastFetchMs: Long = 0L,
        /** Consecutive failed fetches, as [RoadTypeTracker.State.failures]. */
        val failures: Int = 0,
        val headingDeg: Double = 0.0,
    )

    fun needsWays(state: State, at: LatLon, nowMs: Long): Boolean {
        val fromCenter = state.waysCenter?.let { RoadRoulette.distanceMeters(it, at) } ?: Double.MAX_VALUE
        val gapMs = backoffDelayMs(RoadTypeTracker.FETCH_THROTTLE_MS, SpeedLimitTracker.MAX_BACKOFF_MS, state.failures)
        return fromCenter > FETCH_RADIUS_M - FETCH_MARGIN_M && nowMs - state.lastFetchMs > gapMs
    }

    fun fetchStarted(state: State, nowMs: Long): State = state.copy(lastFetchMs = nowMs)

    /** A **null** [ways] is a failed fetch: the old roads stay and [needsWays] backs off. An
     *  **empty** one is a real answer, "no roads here", and replaces them like any other. */
    fun withWays(state: State, ways: List<RoadTypeTracker.ClassifiedWay>?, center: LatLon): State =
        if (ways == null) {
            state.copy(failures = state.failures + 1)
        } else {
            state.copy(ways = ways, waysCenter = center, failures = 0)
        }

    fun onFix(state: State, bearingDeg: Double?, speedMps: Double): State =
        if (bearingDeg == null || speedMps < HEADING_MIN_MPS) state else state.copy(headingDeg = bearingDeg)

    /** The roads, then the [route] if there is one. */
    fun lines(state: State, route: List<LatLon>?): List<MinimapLine> =
        state.ways.map { MinimapLine(kindOf(it.highwayClass), it.points) } +
            listOfNotNull(route?.let { MinimapLine(MinimapKind.ROUTE, it) })

    /** Wider at speed, so the next turn is on screen roughly 25 s before it arrives. */
    fun radiusFor(speedMps: Double): Int =
        (speedMps * LOOKAHEAD_S).coerceIn(MIN_RADIUS_M, MAX_RADIUS_M).roundToInt()

    private fun kindOf(highwayClass: HighwayClass): MinimapKind = when (highwayClass) {
        HighwayClass.MOTORWAY, HighwayClass.ARTERIAL -> MinimapKind.MAJOR
        HighwayClass.LOCAL -> MinimapKind.MINOR
    }
}

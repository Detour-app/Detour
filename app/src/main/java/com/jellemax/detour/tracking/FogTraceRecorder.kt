package com.jellemax.detour.tracking

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.MunicipalityStore
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.TraceStore
import com.jellemax.detour.diag.HeapSample
import com.jellemax.detour.tracking.TripTrackingService.Companion.MUNICIPALITY_LOOKUP_COOLDOWN_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The fog-of-war trace: the decimated points not yet flushed to [TraceStore],
 * the live copy published on the service's `liveTrace`, and the municipality
 * discovery each new point triggers. Lives as long as [TripTrackingService],
 * idle and trip alike — a different lifetime from [TripSession], so its own
 * owner (§8.1). Single writer of [tracePoints] and [liveTrace].
 *
 * The method names match `TripTraces.kt`, iOS `TripRecorder.swift` and the
 * replay docs, which use them as the cross-platform names. [flushTrace] stays
 * synchronous: the service calls it from `onDestroy` after cancelling
 * [serviceScope].
 */
internal class FogTraceRecorder(
    private val serviceScope: CoroutineScope,
    private val liveTrace: MutableStateFlow<List<LatLon>>,
    private val peakLean: () -> Double?,
    private val resetPeakLean: () -> Unit,
) {
    private val tracePoints = ArrayList<TraceStore.TracePoint>()

    private var lastMunicipalityLookupMs = 0L

    /**
     * Trace for the fog-of-war map, decimated to ~25 m spacing, now carrying
     * what the ride was doing at each point as well as where it was.
     *
     * Lean is the peak since the previous point, not the reading at this
     * instant: points are 25 m apart, which is a whole corner at town speed, and
     * the deepest lean through it is the interesting number. Sign is kept, so
     * the peak is the largest magnitude with its direction intact.
     */
    fun addTracePoint(p: LatLon, timeMs: Long, speedMps: Double) {
        val lastTrace = tracePoints.lastOrNull()?.at
        if (lastTrace != null) {
            val gap = RoadRoulette.distanceMeters(lastTrace, p)
            if (gap < 25.0) return
            // Big jump (location off for a while): close this segment first.
            if (gap > 500.0) flushTrace()
        }
        tracePoints.add(
            TraceStore.TracePoint(
                at = p,
                timeMs = timeMs,
                speedKmh = speedMps * 3.6,
                leanDeg = peakLean(),
            )
        )
        resetPeakLean()
        HeapSample.onTracePoint()
        if (tracePoints.size >= 200) flushTrace(keepLast = true)
        liveTrace.value = tracePoints.map { it.at }
        maybeDiscoverMunicipality(p)
    }

    /**
     * Learn the boundary of whatever municipality we just drove into. Points
     * inside a boundary we already hold cost a polygon test and nothing else, so
     * a whole ride through familiar territory makes zero network requests.
     */
    private fun maybeDiscoverMunicipality(p: LatLon) {
        val now = System.currentTimeMillis()
        if (now - lastMunicipalityLookupMs < MUNICIPALITY_LOOKUP_COOLDOWN_MS) return
        if (!MunicipalityStore.needsLookup(p)) return
        lastMunicipalityLookupMs = now
        serviceScope.launch { MunicipalityStore.discoverQuietly(p) }
    }

    fun flushTrace(keepLast: Boolean = false) {
        if (tracePoints.isEmpty()) return
        TraceStore.append(tracePoints)
        val last = tracePoints.lastOrNull()
        tracePoints.clear()
        if (keepLast && last != null) tracePoints.add(last)
        liveTrace.value = tracePoints.map { it.at }
    }
}

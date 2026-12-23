package com.jellemax.detour.data

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * How much of a candidate loop rides roads an earlier loop already used
 * (#1137), so a re-spin from the same spot stops handing back the same ride.
 */
object LoopOverlap {

    /** A point this close to an earlier loop's line counts as the same road. */
    const val SAME_ROAD_METERS = 25.0

    /**
     * How much of a fully repeated loop's curviness score is taken away. A
     * penalty, not a reject: when every roll overlaps, the curviest still wins.
     */
    const val PENALTY_WEIGHT = 0.5

    private const val METERS_PER_DEG_LAT = 111_320.0
    private const val RAD_PER_DEG = 0.017453292519943295

    /**
     * Share (0..1) of [candidate]'s length within [SAME_ROAD_METERS] of any
     * polyline in [previous]. 0.0 with nothing to compare against.
     */
    fun share(candidate: List<LatLon>, previous: List<List<LatLon>>): Double {
        if (candidate.size < 2) return 0.0
        val lines = previous.filter { it.size >= 2 }
        if (lines.isEmpty()) return 0.0
        var total = 0.0
        var shared = 0.0
        for (i in 0 until candidate.size - 1) {
            val a = candidate[i]
            val b = candidate[i + 1]
            val len = RoadRoulette.distanceMeters(a, b)
            total += len
            val mid = LatLon((a.lat + b.lat) / 2, (a.lon + b.lon) / 2)
            if (lines.any { nearLine(mid, it) }) shared += len
        }
        return if (total > 0) shared / total else 0.0
    }

    /** Score taken off a loop that shares [share] of its length with earlier ones. */
    fun penalty(share: Double): Double = share * PENALTY_WEIGHT

    private fun nearLine(p: LatLon, line: List<LatLon>): Boolean {
        val dLat = SAME_ROAD_METERS / METERS_PER_DEG_LAT
        val dLon = dLat / max(cos(p.lat * RAD_PER_DEG), 0.01)
        for (j in 0 until line.size - 1) {
            val a = line[j]
            val b = line[j + 1]
            // Cheap box test first: most segments are nowhere near.
            val inBox = p.lat >= min(a.lat, b.lat) - dLat && p.lat <= max(a.lat, b.lat) + dLat &&
                p.lon >= min(a.lon, b.lon) - dLon && p.lon <= max(a.lon, b.lon) + dLon
            if (inBox && RoadRoulette.distanceToSegmentMeters(p, a, b) <= SAME_ROAD_METERS) return true
        }
        return false
    }
}

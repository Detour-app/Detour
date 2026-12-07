package com.jellemax.detour.car

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Positions along a route line by distance driven, for [NavScreen]'s test
 * drive: Google's Android Auto review needs a way to watch turn-by-turn work
 * without driving, so the screen can feed itself these instead of GPS.
 */
internal class RouteSimulator(private val line: List<LatLon>) {

    data class Pose(val at: LatLon, val bearingDeg: Float, val ended: Boolean)

    private val cumulative: DoubleArray = DoubleArray(line.size).also { acc ->
        for (i in 1 until line.size) acc[i] = acc[i - 1] + RoadRoulette.distanceMeters(line[i - 1], line[i])
    }

    val lengthMeters: Double get() = cumulative.lastOrNull() ?: 0.0

    /** Where the line is [meters] from its start; clamped to its two ends. */
    fun at(meters: Double): Pose? {
        if (line.isEmpty()) return null
        if (line.size == 1) return Pose(line[0], 0f, ended = true)
        val d = meters.coerceIn(0.0, lengthMeters)
        // First segment whose far end is at or past d.
        var i = 1
        while (i < line.size - 1 && cumulative[i] < d) i++
        val a = line[i - 1]
        val b = line[i]
        val segment = cumulative[i] - cumulative[i - 1]
        val t = if (segment > 0.0) (d - cumulative[i - 1]) / segment else 1.0
        val at = LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
        return Pose(at, bearing(a, b), ended = d >= lengthMeters)
    }

    companion object {
        /** A town-and-country pace; the route's own average is used when it has one. */
        const val DEFAULT_MPS = 13.9
        const val MIN_MPS = 8.0
        const val MAX_MPS = 30.0

        fun bearing(a: LatLon, b: LatLon): Float {
            val lat1 = Math.toRadians(a.lat)
            val lat2 = Math.toRadians(b.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val y = sin(dLon) * cos(lat2)
            val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
            return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
        }

        /** The route's average speed, or [DEFAULT_MPS], kept within a believable range. */
        fun paceMps(distanceMeters: Double?, timeMs: Long?): Double {
            if (distanceMeters == null || timeMs == null || timeMs <= 0) return DEFAULT_MPS
            return (distanceMeters / (timeMs / 1000.0)).coerceIn(MIN_MPS, MAX_MPS)
        }
    }
}

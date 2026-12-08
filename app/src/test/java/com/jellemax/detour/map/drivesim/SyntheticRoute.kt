package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RouteResult
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Builds a road as legs of straight road joined by turns, the shape a router
 * hands back: a polyline with a vertex every [STEP_METERS] and one
 * [NavInstruction] per turn, with GraphHopper's sign codes and wording.
 *
 * The same builder draws the path a rider *actually* rides, which is how a
 * scenario says "the route turns right here, the rider turned left": two
 * builders that share their first legs.
 *
 * Deliberately not a router: what a real router does with a real map is T2's
 * and T3's business (docs/NAVIGATION_TEST_BENCH.md). Here the route is taken as
 * truth and only what the app does with it is under test.
 */
internal class SyntheticRoute(private val enu: Enu, startEast: Double = 0.0, startNorth: Double = 0.0) {

    private val xy = mutableListOf(Pair(startEast, startNorth))
    private var course = 0.0
    private val turns = mutableListOf<PendingTurn>()
    private var firstName = "the road"
    private var cruiseMps = 13.9

    private data class PendingTurn(val vertex: Int, val text: String, val sign: Int)

    /** The course the next [straight] leg runs on, compass degrees. */
    fun heading(deg: Double) = apply { course = deg }

    /** The road the route opens on, for the depart instruction's text. */
    fun startOn(name: String) = apply { firstName = name }

    /** The speed the router's `time` assumes on these roads. */
    fun cruise(mps: Double) = apply { cruiseMps = mps }

    /** Straight road for [meters] on the current course. */
    fun straight(meters: Double) = apply {
        val steps = ceil(meters / STEP_METERS).toInt().coerceAtLeast(1)
        val (ux, uy) = SimPath.heading(course)
        val (x0, y0) = xy.last()
        for (k in 1..steps) {
            val d = meters * k / steps
            xy.add(Pair(x0 + ux * d, y0 + uy * d))
        }
    }

    /**
     * Turn by [deltaDeg] (positive right) at the current end, announced as
     * [text]. The sign is chosen from the angle with GraphHopper's buckets, so
     * a scenario can't hand the app a glyph its own angle contradicts. Pass
     * [sign] only for what the angle can't say: a U-turn (-98/8), an exit.
     */
    fun turn(deltaDeg: Double, text: String, sign: Int = signFor(deltaDeg)) = apply {
        turns.add(PendingTurn(xy.size - 1, text, sign))
        course = (course + deltaDeg + 360.0) % 360.0
    }

    /** Bend the road by [deltaDeg] with no instruction, as a curve does. */
    fun bend(deltaDeg: Double) = apply { course = (course + deltaDeg + 360.0) % 360.0 }

    fun path(): SimPath = SimPath(enu, xy.toList())

    /** The route as the app would receive it from the router. */
    fun route(): RouteResult {
        val path = path()
        val starts = listOf(PendingTurn(0, "Continue onto $firstName", 0)) + turns
        val last = xy.size - 1
        val instructions = starts.mapIndexed { k, t ->
            val end = starts.getOrNull(k + 1)?.vertex ?: last
            val meters = path.cum[end] - path.cum[t.vertex]
            NavInstruction(
                text = t.text,
                distanceMeters = meters,
                sign = t.sign,
                startIndex = t.vertex,
                endIndex = end,
                timeMs = (meters / cruiseMps * 1000).toLong(),
            )
        } + NavInstruction(text = "Arrive at destination", distanceMeters = 0.0, sign = 4,
            startIndex = last, endIndex = last, timeMs = 0L)
        return RouteResult(
            polyline = path.latLons,
            waypoints = emptyList(),
            distanceMeters = path.length,
            instructions = instructions,
            timeMs = (path.length / cruiseMps * 1000).toLong(),
        )
    }

    val end: LatLon get() = enu.toLatLon(xy.last().first, xy.last().second)

    companion object {
        /** Vertex spacing. Real routers vary (a few metres in a town, hundreds
         *  on a motorway); 10 m keeps [com.jellemax.detour.data.NavEngine]'s
         *  16-segment window at 160 m, which a 1 Hz rider never outruns. */
        const val STEP_METERS = 10.0

        /** GraphHopper's turn buckets in degrees (its own are radians: 0.2,
         *  0.8, 1.8). Positive is right. */
        fun signFor(deltaDeg: Double): Int {
            val a = abs(deltaDeg)
            val side = if (deltaDeg >= 0) 1 else -1
            return when {
                a < 11.5 -> 0
                a < 45.8 -> side * 1
                a < 103.1 -> side * 2
                else -> side * 3
            }
        }
    }
}

package com.jellemax.detour.map

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.ViaStops
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Covers [NavPolicy.headingOffRoute]'s excuse for a route that crosses itself
 * (#1009, PR #1068 review): east under a bridge, a 270° loop ramp to the
 * right, then north over the same bridge. Near the crossing the forward snap
 * can settle on the upper road, 90° from a rider still on the lower one, and
 * stay there. Seeded noisy rides, because one hand-placed fix proves nothing
 * about a tie GPS noise decides. Its own class: [NavPolicyTest] is at
 * detekt's size limit.
 */
class NavPolicyCloverleafTest {

    /** Every speed and noise level, loop and road density, 50 seeded rides
     *  each. Before the fix: 145 false reroutes in these 2,250 rides. */
    @Test
    fun aNoisyRideThroughACloverleafNeverHeadsOffRoute() {
        val rides = listOf(2.0 to 15.0, 4.0 to 11.0, 4.0 to 20.0, 3.0 to 8.0, 5.0 to 25.0).flatMap { ns ->
            listOf(8, 12, 18).flatMap { loop -> listOf(10.0, 25.0, 400.0).map { road -> Triple(ns, loop, road) } }
        }
        val falseReroutes = rides.flatMap { (ns, loop, road) ->
            val line = cloverleaf(loop, road)
            (0 until 50).mapNotNull { seed ->
                firstHeadingOffStreak(line, line, ns.first, ns.second, java.util.Random(seed.toLong()))
                    ?.let { "${ns.first} m @ ${ns.second} m/s, loop $loop, road $road m, seed $seed: $it" }
            }
        }
        assertTrue("${falseReroutes.size} false reroutes: ${falseReroutes.take(20)}", falseReroutes.isEmpty())
    }

    /** What [aNoisyRideThroughACloverleafNeverHeadsOffRoute] allows does not
     *  hide a rider who rode straight on past a corner or took the other
     *  branch of a fork: the excuse takes a segment the rider is alongside,
     *  not one whose end the rider has passed. */
    @Test
    fun leavingTheRouteAtACornerOrAForkIsStillHeadingOffRoute() {
        val corner = listOf(local(0.0, 0.0), local(300.0, 0.0), local(300.0, 300.0))
        val straightOn = listOf(local(0.0, 0.0), local(600.0, 0.0))
        val fork = listOf(local(0.0, 0.0), local(0.0, 300.0), local(200.0, 500.0))
        val otherBranch = listOf(local(0.0, 0.0), local(0.0, 300.0), local(-200.0, 500.0))
        for ((route, ridden) in listOf(corner to straightOn, fork to otherBranch)) {
            for (seed in 0 until 20) {
                val streak = firstHeadingOffStreak(route, ridden, 2.0, 15.0, java.util.Random(seed.toLong()))
                assertTrue("missed: rider left the route, seed $seed", streak != null)
            }
        }
    }

    /** East along y = 0 with vertices every [roadSpacing] m through the
     *  bridge at the origin, a 30 m-radius loop of [loopSegments] segments,
     *  north along x = 0 over the bridge. */
    private fun cloverleaf(loopSegments: Int, roadSpacing: Double): List<LatLon> {
        val r = 30.0
        val lower = generateSequence(-400.0) { it + roadSpacing }.takeWhile { it < r }.map { local(it, 0.0) }
        val loop = (0..loopSegments).map { k ->
            val a = 1.5 * PI * k / loopSegments
            local(r + r * sin(a), -r + r * cos(a))
        }
        val upper = generateSequence(-r + roadSpacing) { it + roadSpacing }.takeWhile { it < 400.0 }
            .map { local(0.0, it) }
        return lower.toList() + loop + upper.toList() + local(0.0, 400.0)
    }

    /** A point [x] m east and [y] m north of 52° N 5° E. */
    private fun local(x: Double, y: Double) = LatLon(52.0 + y / METERS_PER_DEG_LAT, 5.0 + x / METERS_PER_DEG_LON)

    /**
     * Rides [ridden] at [speed] m/s, one fix a second with [noise] m of GPS
     * noise and 3° of course noise, snapped forward along [route] the way the
     * phone and the car snap it. Where the first run of
     * [NavPolicy.OFF_ROUTE_CONFIRM_FIXES] heading-off fixes ends, or null.
     */
    private fun firstHeadingOffStreak(
        route: List<LatLon>,
        ridden: List<LatLon>,
        noise: Double,
        speed: Double,
        rng: java.util.Random,
    ): String? {
        var ride: ViaStops.Ride? = null
        var run = 0
        var meters = 0.0
        for (i in 0 until ridden.size - 1) {
            val dx = (ridden[i + 1].lon - ridden[i].lon) * METERS_PER_DEG_LON
            val dy = (ridden[i + 1].lat - ridden[i].lat) * METERS_PER_DEG_LAT
            val len = hypot(dx, dy)
            val course = Math.toDegrees(atan2(dx, dy))
            while (meters < len) {
                val pos = LatLon(
                    ridden[i].lat + (dy * meters / len + rng.nextGaussian() * noise) / METERS_PER_DEG_LAT,
                    ridden[i].lon + (dx * meters / len + rng.nextGaussian() * noise) / METERS_PER_DEG_LON,
                )
                val noisyCourse = ((course + rng.nextGaussian() * 3.0 + 720.0) % 360.0).toFloat()
                ride = ViaStops.follow(ride, route, emptyList(), pos, NavPolicy.OFF_ROUTE_METERS)
                run = if (NavPolicy.headingOffRoute(noisyCourse, speed, route, pos, ride.along)) run + 1 else 0
                if (run >= NavPolicy.OFF_ROUTE_CONFIRM_FIXES) return "segment $i at ${meters.toInt()} m"
                meters += speed
            }
            meters -= len
        }
        return null
    }

    private companion object {
        const val METERS_PER_DEG_LAT = 111_320.0
        val METERS_PER_DEG_LON = METERS_PER_DEG_LAT * cos(52.0 * PI / 180.0)
    }
}

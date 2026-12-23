package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.data.RoutingClient
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A route a real GraphHopper returned, recorded by
 * `tools/nav-bench/record-golden.sh` into testdata/nav/golden/ (T1 of
 * docs/NAVIGATION_TEST_BENCH.md): the response, parsed by the app's own
 * [RoutingClient.parseRoute], and the points the request asked for.
 *
 * The response is taken as truth. What the router chose is T2's and T3's
 * business; here only what the app does with the route is under test.
 */
internal class GoldenRoute(val name: String, val route: RouteResult, val requested: List<LatLon>) {

    /** Where the rider asked to go: the request's last point, not the snapped end. */
    val destination: LatLon get() = requested.last()

    /** The route's polyline in local metres, with the start as origin. */
    val path: SimPath = Enu(route.polyline.first()).let { enu ->
        SimPath(enu, route.polyline.map { enu.east(it) to enu.north(it) })
    }

    /** Per instruction, the metres along [path] where it starts and the speed
     *  the router's own `time` for it assumes. Zero-length instructions (a
     *  via, the finish) have no speed and are skipped. */
    private val speeds: List<Pair<Double, Double>> = route.instructions
        .mapNotNull { ins ->
            val ms = ins.timeMs?.takeIf { it > 0L && ins.distanceMeters > 0.0 } ?: return@mapNotNull null
            path.cum[ins.startIndex] to ins.distanceMeters / (ms / MS_PER_S)
        }

    /** The router's speed at [s] metres along [path]. */
    fun speedAt(s: Double): Double = speeds.lastOrNull { it.first <= s }?.second ?: speeds.first().second

    /** A rider on [path] at the router's speed, with no slowing for corners:
     *  GraphHopper's per-instruction time already averages that in. */
    fun rider(onPath: SimPath = path): SimRider =
        SimRider(onPath, speeds.maxOf { it.second }, cornerMps = Double.POSITIVE_INFINITY, cruiseAt = ::speedAt)

    fun trip(): SimTrip = SimTrip(route, destination, path)

    companion object {
        private const val MS_PER_S = 1000.0
        private const val DIR_PROPERTY = "detour.navGoldenDir"
        const val RESPONSE = ".response.json"
        const val META = ".meta.json"
        const val EXPECTED = ".expected.txt"

        /** The recordings directory, passed in by app/build.gradle.kts. */
        val dir: File
            get() = File(System.getProperty(DIR_PROPERTY) ?: error("$DIR_PROPERTY is not set; run through Gradle"))

        fun all(): List<GoldenRoute> = dir.listFiles { f -> f.name.endsWith(RESPONSE) }.orEmpty()
            .map { it.name.removeSuffix(RESPONSE) }
            .sorted()
            .map(::load)
            .also { check(it.isNotEmpty()) { "no golden routes in $dir" } }

        fun load(name: String): GoldenRoute {
            val meta = Json.parseToJsonElement(File(dir, "$name$META").readText()).jsonObject
            val points = meta.getValue("points").jsonArray.map { p ->
                val (lat, lon) = p.jsonArray.map { it.jsonPrimitive.double }
                LatLon(lat, lon)
            }
            return GoldenRoute(name, RoutingClient.parseRoute(File(dir, "$name$RESPONSE").readText()), points)
        }
    }
}

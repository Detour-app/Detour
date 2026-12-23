package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.TreeMap

/**
 * What a device's navigation trace (the debug build's `NavTrace`, #1202) says
 * was put into the session: the routes the router gave it, and when. With the
 * replayed fixes, that is all the simulator needs to say what the app should
 * have shown and said.
 */
internal class DeviceTrace private constructor(
    private val route: RouteResult,
    private val destination: LatLon,
    private val answers: List<SimAnswer>,
    private val clock: TreeMap<Long, Long>,
) {
    /**
     * The same session, headless, over the replay route file's [points]: a
     * second apart, with speed and course from the gap to the next point as
     * `ReplayLocationSource` derives them. Guidance starts while the rider
     * stands at the first point, as on the device, so the first events are
     * before t=0. A reroute gets the device's answer, as late as the device
     * got it; one the device never made fails. Dwells and cooldowns run on the
     * device's own clock readings, so its pacing is not a difference.
     */
    fun simulate(points: List<LatLon>): SimRun {
        val left = ArrayDeque(answers)
        val session = SimNavSession(SimTrip(route, destination), rerunOnNewRoute = true, clockMs = ::clockAt) { _, _ ->
            left.removeFirstOrNull() ?: SimAnswer(null)
        }
        var along = 0.0
        for (t in -HOLD_FIXES..points.lastIndex) {
            val here = points[t.coerceAtLeast(0)]
            val next = points[(t + 1).coerceIn(0, points.lastIndex)]
            val meters = RoadRoulette.distanceMeters(here, next)
            val course = if (here != next) RoadRoulette.bearingDeg(here, next).toFloat() else null
            val fix = SimFix(here, course, meters.toFloat().toDouble(), REPLAY_ACCURACY_M)
            val truth = SimTruth(along, null, RoadRoulette.distanceMeters(here, destination))
            if (session.onFix(t.toLong(), fix, truth)) break
            along += meters
        }
        return session.result()
    }

    /** The device's drive clock at fix [t]; counted at a second a fix from the
     *  nearest one it recorded, for the hold and for a fix it never saw. */
    private fun clockAt(t: Long): Long {
        val (index, ms) = clock.floorEntry(t) ?: clock.firstEntry() ?: return NO_CLOCK_START_MS + t * MS_PER_S
        return ms + (t - index) * MS_PER_S
    }

    companion object {
        private const val MS_PER_S = 1_000L

        /** For a trace from before `fix` lines: any time well past zero. */
        private const val NO_CLOCK_START_MS = 10_000_000L

        /** Fixes stood at the start before the replay begins. */
        private const val HOLD_FIXES = 3

        /** `ReplayLocationSource.fixAt`'s. */
        private const val REPLAY_ACCURACY_M = 4.0

        fun parse(text: String): DeviceTrace {
            val lines = text.lines().filter { it.isNotBlank() }.map { it.split('\t') }
            val dest = lines.firstNotNullOfOrNull { f -> f.firstOrNull { it.startsWith("dest=") } }
                ?: error("the trace has no destination; a loop can't be compared")
            val (lat, lon) = dest.removePrefix("dest=").split(',').map { it.toDouble() }
            val routes = lines.filter { it[1] == "route" }.map { route(Json.parseToJsonElement(it[2]).jsonObject) }
            check(routes.isNotEmpty()) { "the trace has no route" }
            val answers = answers(lines, ArrayDeque(routes.drop(1)))
            return DeviceTrace(routes.first(), LatLon(lat, lon), answers, clock(lines))
        }

        /** Requests and outcomes come in pairs: the app has one in flight at a time. */
        private fun answers(lines: List<List<String>>, fresh: ArrayDeque<RouteResult>): List<SimAnswer> {
            var asked = 0L
            return lines.mapNotNull { f ->
                val t = f[0].removePrefix("t=").toLong()
                when (f[1]) {
                    "reroute_request" -> null.also { asked = t }
                    "reroute" -> SimAnswer(if ("ok=true" in f) fresh.removeFirstOrNull() else null, t - asked)
                    else -> null
                }
            }
        }

        /** Drive-clock ms by fix number. The hold before the route is a replay
         *  too, so only what follows the last `replay` counts. */
        private fun clock(lines: List<List<String>>): TreeMap<Long, Long> =
            lines.drop(lines.indexOfLast { it[1] == "replay" } + 1).filter { it[1] == "fix" }
                .associateTo(TreeMap()) { it[2].toLong() to it[3].toLong() }

        private fun route(json: JsonObject) = RouteResult(
            polyline = json.getValue("points").jsonArray.map { p ->
                LatLon(p.jsonArray[0].jsonPrimitive.double, p.jsonArray[1].jsonPrimitive.double)
            },
            waypoints = emptyList(),
            distanceMeters = null,
            instructions = json.getValue("instructions").jsonArray.map { it.jsonObject }.map { ins ->
                fun num(key: String) = ins.getValue(key).jsonPrimitive.int
                NavInstruction(
                    text = ins.getValue("text").jsonPrimitive.content,
                    distanceMeters = ins.getValue("distance").jsonPrimitive.double,
                    sign = num("sign"),
                    startIndex = num("start"),
                    endIndex = num("end"),
                    exitNumber = num("exit"),
                )
            },
        )

        /** A replay route file: `lon lat` a line, unreadable lines skipped, as
         *  `ReplayLocationSource.readRoute` does. */
        fun readFixes(text: String): List<LatLon> = text.lines().mapNotNull { line ->
            val parts = line.trim().split(Regex("[ ,\t]+"))
            val lon = parts.getOrNull(0)?.toDoubleOrNull()
            val lat = parts.getOrNull(1)?.toDoubleOrNull()
            if (lon == null || lat == null) null else LatLon(lat, lon)
        }
    }
}

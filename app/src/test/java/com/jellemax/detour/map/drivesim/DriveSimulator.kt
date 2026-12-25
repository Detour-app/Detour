package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.HeadingHint
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RouteResult
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * What the rider does: rides [path] at up to [cruiseMps], slowing for its
 * corners, stopping where [stops] say, and losing GPS over [dropouts].
 * Distances are metres along [path].
 */
internal data class SimRider(
    val path: SimPath,
    val cruiseMps: Double,
    /** (at metres, for seconds): a standstill. */
    val stops: List<Pair<Double, Double>> = emptyList(),
    /** Metre ranges along [path] with no fixes at all: a tunnel. */
    val dropouts: List<ClosedFloatingPointRange<Double>> = emptyList(),
    /** Seconds stood still at the end of [path] before the run gives up. */
    val dwellAtEndS: Double = 30.0,
    /** Speed through a corner of 60° or more, and the braking that reaches it. */
    val cornerMps: Double = 6.0,
    val decelMps2: Double = 2.0,
    /** The speed held at metres along [path] away from corners, when it
     *  varies: a recorded route's per-instruction speed. [cruiseMps] if null. */
    val cruiseAt: ((Double) -> Double)? = null,
) {
    private val corners = path.corners()

    /** The speed the rider holds at [s]: cruise, capped near each corner by
     *  what braking at [decelMps2] allows. */
    fun speedAt(s: Double): Double {
        var v = cruiseAt?.invoke(s) ?: cruiseMps
        for ((at, deg) in corners) {
            val vTurn = if (deg >= 60.0) cornerMps else (cornerMps + cruiseMps) / 2
            v = min(v, sqrt(vTurn * vTurn + 2 * decelMps2 * abs(s - at)))
        }
        return v
    }
}

/** One line of a run's transcript. [t] is seconds since the start. */
internal sealed interface SimEvent {
    val t: Long

    /** [text] was spoken. [trueMetersToTurn] is how far the rider really was
     *  from the instruction it is about (null when not about a turn on the
     *  route the rider is on); [speedMps] what they were doing. */
    data class Spoken(
        override val t: Long,
        val text: String,
        val instruction: NavInstruction?,
        val trueMetersToTurn: Double?,
        val speedMps: Double,
    ) : SimEvent

    /** The banner turned to [instruction], [metersToTurn] (as the app shows
     *  it) ahead, with the rider [trueAlongMeters] along their path. */
    data class Banner(
        override val t: Long,
        val instruction: NavInstruction,
        val metersToTurn: Double,
        val trueAlongMeters: Double,
    ) : SimEvent

    /** The "Off route" banner came on. */
    data class OffRouteShown(override val t: Long, val trueAlongMeters: Double) : SimEvent

    /** ...and went off again. */
    data class OffRouteCleared(override val t: Long, val trueAlongMeters: Double) : SimEvent

    data class RerouteRequested(override val t: Long) : SimEvent

    /** The request's answer: a fresh route, or none. */
    data class Rerouted(override val t: Long, val trueAlongMeters: Double, val succeeded: Boolean) : SimEvent

    data class Arrived(override val t: Long, val metersFromDestination: Double) : SimEvent
}

/** Everything a run produced. */
internal data class SimRun(val events: List<SimEvent>, val fixes: Int, val routes: List<RouteResult>) {
    val spoken get() = events.filterIsInstance<SimEvent.Spoken>()
    val reroutes get() = events.filterIsInstance<SimEvent.Rerouted>()
    val arrivals get() = events.filterIsInstance<SimEvent.Arrived>()
    val offRouteShown get() = events.filterIsInstance<SimEvent.OffRouteShown>()

    /** The transcript as text, one event a line: the format T1 golden files
     *  and the on-device transcript (T5) are meant to share. */
    fun transcript(): String = events.joinToString("\n") { e ->
        when (e) {
            is SimEvent.Banner -> "t=${e.t}\tbanner\tsign=${e.instruction.sign}" +
                (if (e.instruction.exitNumber != 0) " exit=${e.instruction.exitNumber}" else "") +
                "\t\"${e.instruction.text}\"\tin=${e.metersToTurn.toInt()}m\tat=${e.trueAlongMeters.toInt()}m"
            is SimEvent.Spoken -> "t=${e.t}\tspeak\t\"${e.text}\"" +
                (e.trueMetersToTurn?.let { "\tturn_in=${it.toInt()}m" } ?: "")
            is SimEvent.OffRouteShown -> "t=${e.t}\toff_route\tat=${e.trueAlongMeters.toInt()}m"
            is SimEvent.OffRouteCleared -> "t=${e.t}\ton_route\tat=${e.trueAlongMeters.toInt()}m"
            is SimEvent.RerouteRequested -> "t=${e.t}\treroute_request"
            is SimEvent.Rerouted -> "t=${e.t}\treroute\tat=${e.trueAlongMeters.toInt()}m\tok=${e.succeeded}"
            is SimEvent.Arrived -> "t=${e.t}\tarrive\tfrom_dest=${e.metersFromDestination.toInt()}m"
        }
    }
}

/**
 * What a session navigates: the [route] as the app received it, the
 * [destination] the rider asked for, and the same route as a [routePath] in
 * local metres — ground truth for how far the rider really is from a turn.
 * [routePath] is null when the scenario has none to give.
 */
internal data class SimTrip(val route: RouteResult, val destination: LatLon, val routePath: SimPath? = null)

/**
 * A rider on a road, simulated: [rider] moves along their path a second at a
 * time, [gps] says where the receiver puts them, and each fix goes through
 * [SimNavSession], the app's per-fix loop.
 */
internal class DriveSimulator(
    private val trip: SimTrip,
    private val rider: SimRider,
    private val gps: GpsErrorModel,
    private val seed: Long,
    /** A fresh route from where the rider is, or null for a failed request.
     *  Answers at once. */
    private val reroute: (pos: LatLon, heading: HeadingHint?) -> RouteResult? = { _, _ -> null },
) {
    /** Ride until arrival, until [SimRider.dwellAtEndS] after the end of the
     *  rider's path, or for [maxSeconds]. */
    fun run(maxSeconds: Int = 3_600): SimRun = Ride().run(maxSeconds)

    /** One run's state: the rider's and the receiver's. */
    private inner class Ride {
        private val receiver = SimReceiver(gps, Random(seed))
        private val enu = rider.path.enu
        private val session = SimNavSession(trip) { pos, heading -> SimAnswer(reroute(pos, heading)) }

        private var s = 0.0
        private var routeS = 0.0
        private var stopIdx = 0
        private var stoppedLeft = 0.0
        private var dwell = 0.0

        fun run(maxSeconds: Int): SimRun {
            var t = 0
            var arrived = false
            while (t <= maxSeconds && !arrived) {
                val v = move(t)
                if (dwell > rider.dwellAtEndS) break
                // Where the rider truly is, followed on the route's geometry
                // even through a dropout, so a jump never loses them.
                val truth = rider.path.pointAt(s)
                // Forward only: on a route that comes back along the same road
                // (a U-turn at a stop), the way out is as near as the way back.
                trip.routePath?.let {
                    val at = enu.toLatLon(truth.first, truth.second)
                    routeS = it.nearestS(at, near = routeS, behind = TRUTH_BEHIND_M)
                }
                val inDropout = rider.dropouts.any { s in it }
                arrived = !inDropout && session.onFix(t.toLong(), receive(truth, v), truthAt(truth))
                t++
            }
            return session.result()
        }

        /** Moves the rider one second on; returns the speed held. */
        private fun move(t: Int): Double {
            val v = when {
                stoppedLeft > 0.0 -> {
                    stoppedLeft -= 1.0
                    0.0
                }
                s >= rider.path.length -> {
                    dwell += 1.0
                    0.0
                }
                else -> rider.speedAt(s)
            }
            if (t > 0) s = min(rider.path.length, s + v)
            val nextStop = rider.stops.getOrNull(stopIdx)
            if (nextStop != null && s >= nextStop.first) {
                s = nextStop.first
                stoppedLeft = nextStop.second
                stopIdx++
            }
            return v
        }

        /** The fix the receiver reports for a rider at [truth] doing [v]. */
        private fun receive(truth: Pair<Double, Double>, v: Double): SimFix {
            val (ee, en) = receiver.error(1.0)
            val course = if (v >= 0.5) {
                ((rider.path.courseAt(s) + receiver.courseError() + 360.0) % 360.0).toFloat()
            } else null
            return SimFix(enu.toLatLon(truth.first + ee, truth.second + en), course, v, gps.reportedAccuracy)
        }

        /** Measured on the route's own geometry where it has one, since the
         *  rider's rounded path is a few metres shorter per corner. */
        private fun truthAt(at: Pair<Double, Double>): SimTruth {
            val dest = enu.east(trip.destination) to enu.north(trip.destination)
            return SimTruth(s, routeS, hypot(at.first - dest.first, at.second - dest.second))
        }
    }

    companion object {
        /** How far back along the route the rider's true position may be
         *  found from the last fix's: a rider who obeys rides forward. */
        private const val TRUTH_BEHIND_M = 5.0

        /** A two-instruction route along [path] from [fromMeters] to its end:
         *  what a reroute onto the road the rider is already on comes back as. */
        fun routeAlong(path: SimPath, fromMeters: Double): RouteResult {
            val startIdx = path.cum.indexOfFirst { it >= fromMeters }.coerceIn(0, path.xy.size - 2)
            val line = path.latLons.subList(startIdx, path.latLons.size)
            val last = line.size - 1
            val meters = path.length - path.cum[startIdx]
            return RouteResult(
                polyline = line,
                waypoints = emptyList(),
                distanceMeters = meters,
                instructions = listOf(
                    NavInstruction("Continue", meters, 0, 0, last),
                    NavInstruction("Arrive at destination", 0.0, 4, last, last),
                ),
            )
        }
    }
}

package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.HeadingHint
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.map.NavPolicy
import com.jellemax.detour.ui.MapScreenState
import com.jellemax.detour.ui.SpinResult
import com.jellemax.detour.ui.progressOn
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
 * A navigation session run headless: the phone's per-fix loop
 * (`ui/MapNavigation.kt`, `MapNavigationSession`) for an A→B route with no
 * planned stops, with the I/O taken out — speech is recorded, the reroute
 * request is [reroute] and answers at once.
 *
 * What it runs: the app's own `progressOn` (`ui/MapNavigation.kt`) on a
 * [MapScreenState], which places the rider forward only ([NavEngine.progressAlong]
 * on `MapScreenState.followRoute`) and gives the windowed snap the heading
 * check reads; then [NavPolicy.trackOffRoute], [NavPolicy.trackStopped],
 * [NavAnnouncer.onProgress] and [NavPolicy.decide], in that order, on the
 * drive clock. If that loop changes, this has to follow — the bench tests the
 * shared rules, not a copy of them, but the order they are called in is
 * copied here.
 *
 * Not mirrored: planned via stops, the
 * marker's per-frame snap, and the reroute's network latency.
 */
internal class DriveSimulator(
    private val trip: SimTrip,
    private val rider: SimRider,
    private val gps: GpsErrorModel,
    private val seed: Long,
    /** A fresh route from where the rider is, or null for a failed request. */
    private val reroute: (pos: LatLon, heading: HeadingHint?) -> RouteResult? = { _, _ -> null },
) {
    /** Ride until arrival, until [SimRider.dwellAtEndS] after the end of the
     *  rider's path, or for [maxSeconds]. */
    fun run(maxSeconds: Int = 3_600): SimRun = Session().run(maxSeconds)

    /** One run's state: the rider's, the receiver's and the app's. */
    private inner class Session {
        private val receiver = SimReceiver(gps, Random(seed))
        private val enu = rider.path.enu
        private val announcer = NavAnnouncer()
        private val events = mutableListOf<SimEvent>()
        private val routes = mutableListOf(trip.route)
        private var fixes = 0

        // The rider.
        private var s = 0.0
        private var routeS = 0.0
        private var stopIdx = 0
        private var stoppedLeft = 0.0
        private var dwell = 0.0

        // The app, as MapNavigationSession holds it.
        private var current = trip.route
        private var onPlannedRoute = true
        private val screen = MapScreenState(SpinResult(trip.destination, route = trip.route, navigating = true), null)
        private var offRoute: NavPolicy.OffRouteStreak? = null
        private var stoppedSince: Long? = null
        private var attempts = NavPolicy.RerouteAttempts()
        private var shown = false
        private var banner: NavInstruction? = null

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
                arrived = !inDropout && onFix(t, v, truth)
                t++
            }
            return SimRun(events, fixes, routes)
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

        /** One fix through the app's loop; true once the session arrived. */
        private fun onFix(t: Int, v: Double, truth: Pair<Double, Double>): Boolean {
            val (ee, en) = receiver.error(1.0)
            val pos = enu.toLatLon(truth.first + ee, truth.second + en)
            val course = if (v >= 0.5) {
                ((rider.path.courseAt(s) + receiver.courseError() + 360.0) % 360.0).toFloat()
            } else null
            val now = CLOCK_START_MS + t * 1_000L
            fixes++

            val (progress, along) = progressOn(screen, current, pos) ?: return false
            val headingOff = NavPolicy.headingOffRoute(course, v, current.polyline, pos, along)
            offRoute = NavPolicy.trackOffRoute(
                offRoute, progress.offRouteMeters, gps.reportedAccuracy, headingOff, now, now,
            )
            val nowShown = NavPolicy.offRouteConfirmed(offRoute, now)
            if (nowShown && !shown) events += SimEvent.OffRouteShown(t.toLong(), s)
            shown = nowShown
            progress.nextInstruction?.takeIf { it != banner }?.let {
                banner = it
                events += SimEvent.Banner(t.toLong(), it, progress.distanceToTurnMeters, s)
            }
            stoppedSince = NavPolicy.trackStopped(stoppedSince, v, now)
            attempts = attempts.afterFix(offRoute)

            // The reroute answers at once here, so none is ever in flight.
            announcer.onProgress(progress, v, offRoute = shown, rerouting = false)
                ?.let { text -> spoke(t, text, progress.nextInstruction, v) }

            val toDest = NavPolicy.ToDestination(RoadRoulette.distanceMeters(pos, trip.destination), stoppedSince)
            return when (NavPolicy.decide(progress, toDest, false, offRoute, false, attempts, now)) {
                NavPolicy.Decision.Arrived -> {
                    val dest = enu.east(trip.destination) to enu.north(trip.destination)
                    events += SimEvent.Arrived(t.toLong(), hypot(truth.first - dest.first, truth.second - dest.second))
                    true
                }
                NavPolicy.Decision.Reroute -> {
                    reroute(t, now, pos, course, v)
                    false
                }
                NavPolicy.Decision.Continue -> false
            }
        }

        /** Records a prompt, with how far the rider truly was from its turn —
         *  measured on the route's own geometry, since the rider's rounded
         *  path is a few metres shorter per corner. [routeS] is this fix's. */
        private fun spoke(t: Int, text: String, ins: NavInstruction?, v: Double) {
            val path = trip.routePath
            val toTurn = if (ins != null && path != null && onPlannedRoute) {
                path.cum[ins.startIndex] - routeS
            } else null
            events += SimEvent.Spoken(t.toLong(), text, ins, toTurn, v)
        }

        private fun reroute(t: Int, now: Long, pos: LatLon, course: Float?, v: Double) {
            if (attempts.announce) events += SimEvent.Spoken(t.toLong(), announcer.rerouting(), null, null, v)
            attempts = attempts.started(now)
            val fresh = reroute(pos, NavPolicy.headingHint(course, v))
            if (fresh != null) {
                current = fresh
                screen.route = fresh
                onPlannedRoute = false
                routes += fresh
                attempts = attempts.succeeded()
                offRoute = null
                announcer.routeChanged()
            } else {
                attempts = attempts.failed("No route")
            }
            events += SimEvent.Rerouted(t.toLong(), s, fresh != null)
        }
    }

    companion object {
        /** The drive clock at the first fix: well past zero, as a real one is,
         *  so the first reroute is not held by a cooldown from "time 0". */
        private const val CLOCK_START_MS = 10_000_000L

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

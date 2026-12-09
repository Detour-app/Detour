package com.jellemax.detour.map

import com.jellemax.detour.data.HeadingHint
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.RoadRoulette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * When a navigation session has arrived, and when it should ask for a fresh
 * route. Pure: values in, one decision out, no clock of its own and no I/O.
 *
 * Two surfaces drive navigation off the same GPS pipeline - the phone map
 * (`ui/MapScreen.kt`'s navigating LaunchedEffect) and Android Auto
 * (`car/NavScreen.kt`'s onFix) - and each carried its own copy of these two
 * tests, the car's under a comment admitting it. Two copies is two chances to
 * get a bound wrong on one surface only.
 *
 * App-only although nothing here is Android: iOS navigation has no reroute
 * policy or heading hint yet (it sends `heading = nil`), so there is no second
 * caller to share with. The heading rules ([headingHint], [startHeadingHint])
 * stay next to [rerouteHeadingPenaltySec], and the object moves to `commonMain`
 * whole, with its tests, when iOS gains one.
 */
internal object NavPolicy {

    /** Inside this much remaining route, and still on it, the trip has arrived. */
    const val ARRIVE_METERS = 40.0

    /** How far off the drawn line counts as off route: arrival must be inside
     *  this bound, a reroute outside it. */
    const val OFF_ROUTE_METERS = 60.0

    /** A fix counts as off route only past this many times its own reported
     *  accuracy (when that is more than [OFF_ROUTE_METERS]): a 70 m fix claiming
     *  ±80 m says nothing about which road the rider is on. */
    const val OFF_ROUTE_ACCURACY_FACTOR = 1.5

    /** Consecutive off-route fixes that confirm the rider has left the line
     *  (#1008). One multipath jump in a built-up area is one fix. */
    const val OFF_ROUTE_CONFIRM_FIXES = 3

    /** ...or this long off route on the drive clock, whichever comes first, so
     *  a sparse fix stream still reroutes in bounded time. */
    const val OFF_ROUTE_CONFIRM_MS = 4_000L

    /** Below this speed GPS course is too loose to call a rider off route on
     *  (#1009): a rider filtering through a car park or a junction queue
     *  points every which way while on the line. 5 m/s = 18 km/h. */
    const val HEADING_OFF_ROUTE_MIN_SPEED_MPS = 5.0

    /** How far GPS course may differ from the road the rider is snapped to
     *  before the fix counts as off route even inside [OFF_ROUTE_METERS]
     *  (#1009). A curve or a lane change stays well inside it; a slip road
     *  peeling off a motorway, or the other branch of a split, leaves it. */
    const val HEADING_OFF_ROUTE_DEG = 60.0

    /** How many segments either side of the snapped one [headingOffRoute]
     *  looks at for the same tarmac ridden the other way (#1009). On an
     *  out-and-back a metre of GPS noise can settle [NavEngine.advance]'s tie
     *  up to a whole window ahead, onto the other leg, and the leg the rider
     *  is really on can be that far back again: twice the window covers both. */
    const val HEADING_TIE_SEGMENTS = 2 * NavEngine.ADVANCE_SEGMENTS

    /** A segment ahead this close to as near the rider as the snapped one is
     *  the same road (#1009): an out-and-back's two legs share their tarmac,
     *  and GPS puts the rider a metre or two nearer either. */
    const val HEADING_TIE_METERS = 5.0

    /** Degrees in a full turn, for wrapping a course difference at north. */
    private const val FULL_TURN_DEG = 360.0
    private const val HALF_TURN_DEG = 180.0

    /** Metres per degree of latitude, the figure [NavEngine.advance] projects with. */
    private const val METERS_PER_DEG_LAT = 111_320.0

    /** Minimum gap between reroute requests. Both call sites stamp on request
     *  rather than on success, so a failed reroute is retried after the cooldown
     *  rather than immediately. Doubles per failure up to
     *  [REROUTE_MAX_COOLDOWN_MS] ([rerouteCooldownMs], #1010). */
    const val REROUTE_COOLDOWN_MS = 15_000L

    /** Under this speed the rider counts as stopped, for [trackStopped]. */
    const val PARKED_SPEED_MPS = 1.5

    /** Stopped this long on the drive clock, close enough to the destination,
     *  and the session has arrived even short of the route's end (#1011). */
    const val PARKED_ARRIVE_MS = 15_000L

    /** Straight-line distance from the destination itself - not from the
     *  route's end - inside which a stop counts as arriving (#1011). The router
     *  snaps a shop, car park or address point to the nearest road, often
     *  50-150 m from where the line ends or where the rider actually parks. */
    const val PARKED_ARRIVE_METERS = 150.0

    /** The longest [rerouteCooldownMs] gets: 15 s, 30 s, then 60 s for as long
     *  as requests keep failing. Offline, each attempt is a request left to
     *  time out; past a minute the rider is better served by the old line. */
    const val REROUTE_MAX_COOLDOWN_MS = 60_000L

    /** Below this speed GPS course is noise, so no request carries a heading. */
    const val HEADING_MIN_SPEED_MPS = 2.0

    /**
     * Oldest fix whose course may steer the *first* route of a session.
     *
     * A reroute is decided on the fix that just arrived; Start is pressed
     * whenever, and [com.jellemax.detour.tracking.TripTrackingService.lastFix]
     * is never cleared, so the newest fix can be from a drive that ended an hour
     * ago. Steering a fresh route by that course would be worse than sending none.
     * 10 s tolerates a few missed 1 Hz fixes; past it the request goes out bare,
     * which is what every initial route did before #719.
     */
    const val START_HEADING_MAX_AGE_MS = 10_000L

    /**
     * The heading hint for a route request from a rider moving at [speedMps] on
     * course [bearingDeg]: null while parked or before GPS has a course.
     *
     * Reroutes and the initial route both use it (#719), on phone and car, so
     * the line a session opens with never leaves via an onramp or a turn-around
     * the first reroute would have avoided.
     */
    fun headingHint(bearingDeg: Float?, speedMps: Double): HeadingHint? =
        bearingDeg?.takeIf { speedMps >= HEADING_MIN_SPEED_MPS }
            ?.let { HeadingHint(it.toDouble(), rerouteHeadingPenaltySec(speedMps)) }

    /** [headingHint] for the first route of a session, from a fix [fixAgeMs]
     *  old: none once the fix is past [START_HEADING_MAX_AGE_MS]. */
    fun startHeadingHint(bearingDeg: Float?, speedMps: Double, fixAgeMs: Long): HeadingHint? =
        if (fixAgeMs > START_HEADING_MAX_AGE_MS) null else headingHint(bearingDeg, speedMps)

    /**
     * `heading_penalty` (seconds) for a route request, by current speed.
     *
     * A request made while moving (a reroute, or Start pressed on the move) passes
     * the rider's GPS course to the router as a heading hint so the line continues
     * forward instead of turning them around; this is how hard the router is
     * pushed to obey it. Slow enough to stop safely and a
     * genuine U-turn can still win when it saves real distance. On a 70/90 km/h
     * road a turn-around is unusable, so the penalty there is large enough that
     * GraphHopper only takes one when there is no other way back to the route.
     *
     * 8 m/s ≈ 29 km/h, 17 m/s ≈ 61 km/h. GraphHopper's own default is 300.
     */
    fun rerouteHeadingPenaltySec(speedMps: Double): Int = when {
        speedMps < 8.0 -> 120
        speedMps < 17.0 -> 300
        else -> 1200
    }

    /**
     * Whether to draw the rider on the route's geometry rather than at the raw
     * fix: the marker on the snapped point, the camera on that point and on the
     * segment's bearing (`ui/MapScreen.kt`'s marker loop).
     *
     * [offRouteMeters] is [NavEngine.Along.offRouteMeters] — the *windowed*
     * snap's distance, not [NavEngine.Progress.offRouteMeters]. The per-fix
     * figure measures to the globally nearest point on the route, which on an
     * out-and-back is the other leg; deciding on that parks the marker on a
     * road the rider left half an hour ago.
     *
     * **Two thresholds, because one flips.** A single 60 m test with a fix
     * sitting on it moves the marker up to 60 m and back once a second, and it
     * does that for at least [REROUTE_COOLDOWN_MS] before a fresh route can
     * end it. So: take the snap only when comfortably on the line, and keep it
     * until properly off. The upper bound is [OFF_ROUTE_METERS], because past
     * that [decide] is asking for a new route and this one is not worth
     * drawing. The lower is [ARRIVE_METERS] — borrowed as a magnitude, not as
     * the same quantity (it measures distance *along* the route), so that this
     * file gains no third number to keep in step. The 20 m band it leaves is
     * wider than the error a snap has to tolerate and narrower than the
     * reroute bound, so entering never races the decision to leave.
     *
     * [wasSnapped] is the caller's own last answer. Pure, so the state stays
     * where it can be seen rather than inside this object.
     */
    fun snapToRoute(offRouteMeters: Double, wasSnapped: Boolean): Boolean =
        if (wasSnapped) offRouteMeters <= OFF_ROUTE_METERS else offRouteMeters <= ARRIVE_METERS

    /**
     * Whether a rider on course [courseDeg] at [speedMps] is heading somewhere
     * the route is not (#1009): moving at [HEADING_OFF_ROUTE_MIN_SPEED_MPS] or
     * more, on a course more than [HEADING_OFF_ROUTE_DEG] off [routeBearingDeg].
     * False with no course or no bearing to compare.
     *
     * This is what catches the wrong one of two roads that run side by side:
     * distance alone says nothing until they are [OFF_ROUTE_METERS] apart,
     * which can be hundreds of metres past the exit.
     *
     * [routeBearingDeg] is the *windowed* snap's [NavEngine.Along.bearingDeg],
     * never [NavEngine.Progress.segmentBearingDeg] from the global snap: on a
     * route that rides the same road twice the global snap can sit on the
     * other leg, 180° from the rider, and this would reroute a rider who is on
     * route. One fix proves nothing either; it feeds [trackOffRoute]'s streak.
     */
    fun headingOffRoute(courseDeg: Float?, speedMps: Double, routeBearingDeg: Double?): Boolean {
        if (courseDeg == null || routeBearingDeg == null || speedMps < HEADING_OFF_ROUTE_MIN_SPEED_MPS) return false
        return turnDeg(courseDeg.toDouble(), routeBearingDeg) > HEADING_OFF_ROUTE_DEG
    }

    /**
     * [headingOffRoute] against the rider at [pos] snapped to [along] on
     * [line], allowing for an out-and-back (#1009). Its two legs ride the same
     * tarmac, so every fix on them is a tie between a segment and its reverse,
     * and [NavEngine.advance] can settle it either way: on the outbound leg
     * onto the return one, or after the turn onto the outbound one. Either
     * way [along]'s bearing is 180° from a rider who is on route.
     *
     * So a fix is not heading off route when, within [HEADING_TIE_SEGMENTS]
     * either side of [along]'s, a segment that runs the other way from it is
     * as near the rider (to [HEADING_TIE_METERS]) and matches the course: that
     * is the leg the rider is on.
     *
     * A cloverleaf does the same at any angle: the route passes under a bridge
     * and comes back over it within one window, and a fix by the crossing can
     * leave the forward snap on the upper road, 90° from a rider still on the
     * lower one. So a segment that matches the course and is as near also
     * counts when the rider is *alongside* it, between its ends. A rider who
     * rode straight on past a corner, or took the other branch of a fork, is
     * past the end of the segment that matches, so is still caught.
     */
    fun headingOffRoute(
        courseDeg: Float?,
        speedMps: Double,
        line: List<LatLon>,
        pos: LatLon,
        along: NavEngine.Along?,
    ): Boolean {
        val bearing = along?.bearingDeg
        if (!headingOffRoute(courseDeg, speedMps, bearing) || bearing == null) return false
        val own = segmentFoot(line, along.index, pos)?.meters ?: return true
        val first = max(0, along.index - HEADING_TIE_SEGMENTS)
        val last = min(line.size - 2, along.index + HEADING_TIE_SEGMENTS)
        return (first..last).filter { it != along.index && line[it] != line[it + 1] }.none { i ->
            val foot = segmentFoot(line, i, pos)
            if (foot == null || foot.meters > own + HEADING_TIE_METERS) return@none false
            val other = RoadRoulette.bearingDeg(line[i], line[i + 1])
            val reversed = turnDeg(other, bearing) > HALF_TURN_DEG - HEADING_OFF_ROUTE_DEG
            val alongside = foot.t > 0.0 && foot.t < 1.0
            (reversed || alongside) && !headingOffRoute(courseDeg, speedMps, other)
        }
    }

    /** The smaller angle between two compass bearings, 0..180. */
    private fun turnDeg(a: Double, b: Double): Double {
        val diff = abs(a - b) % FULL_TURN_DEG
        return min(diff, FULL_TURN_DEG - diff)
    }

    /** The nearest point to a fix on a segment: [meters] away, [t] of the way
     *  along it, 0 or 1 when the fix is beyond one of its ends. */
    private data class Foot(val meters: Double, val t: Double)

    /** [Foot] of [pos] on the segment starting at `line[i]`, in the same
     *  local projection [NavEngine.advance] snaps with; null past the end. */
    private fun segmentFoot(line: List<LatLon>, i: Int, pos: LatLon): Foot? {
        val a = line.getOrNull(i) ?: return null
        val b = line.getOrNull(i + 1) ?: return null
        val mPerLat = METERS_PER_DEG_LAT
        val mPerLon = METERS_PER_DEG_LAT * cos(pos.lat * PI / HALF_TURN_DEG)
        val ax = (a.lon - pos.lon) * mPerLon
        val ay = (a.lat - pos.lat) * mPerLat
        val dx = (b.lon - pos.lon) * mPerLon - ax
        val dy = (b.lat - pos.lat) * mPerLat - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else max(0.0, min(1.0, -(ax * dx + ay * dy) / len2))
        return Foot(hypot(ax + t * dx, ay + t * dy), t)
    }

    /**
     * The run of off-route fixes the caller is in, held by the caller between
     * fixes the way [snapToRoute]'s `wasSnapped` is; null while on route.
     *
     * [fixes] counts distinct fixes, [sinceMs] is the drive clock at the first,
     * [lastFixKey] identifies the newest so a caller that re-evaluates the same
     * fix (the phone's effect restarts on a route change too, not only on a new
     * fix) does not count it twice.
     */
    data class OffRouteStreak(val fixes: Int, val sinceMs: Long, val lastFixKey: Long)

    /**
     * The next [OffRouteStreak] after a fix [offRouteMeters] from the line with
     * reported [accuracyMeters]: null once a fix is back on route, else [prev]
     * extended by this fix. Off route means past [OFF_ROUTE_METERS] and past
     * [OFF_ROUTE_ACCURACY_FACTOR] times the fix's accuracy (#1008), or
     * [headingOff] — the caller's [headingOffRoute] for this fix (#1009) —
     * however near the line it is. Both count toward the same streak, so a
     * heading is confirmed the way a distance is, never on one noisy course.
     *
     * [fixKey] is anything unique per fix (its elapsed-realtime stamp); [nowMs]
     * is the same drive clock [decide] gets.
     */
    fun trackOffRoute(
        prev: OffRouteStreak?,
        offRouteMeters: Double,
        accuracyMeters: Double,
        headingOff: Boolean,
        fixKey: Long,
        nowMs: Long,
    ): OffRouteStreak? {
        val bound = maxOf(OFF_ROUTE_METERS, OFF_ROUTE_ACCURACY_FACTOR * accuracyMeters)
        return when {
            offRouteMeters <= bound && !headingOff -> null
            prev == null -> OffRouteStreak(fixes = 1, sinceMs = nowMs, lastFixKey = fixKey)
            prev.lastFixKey == fixKey -> prev
            else -> prev.copy(fixes = prev.fixes + 1, lastFixKey = fixKey)
        }
    }

    /** Whether [streak] has lasted long enough to act on: [OFF_ROUTE_CONFIRM_FIXES]
     *  fixes, or [OFF_ROUTE_CONFIRM_MS] on the drive clock. */
    fun offRouteConfirmed(streak: OffRouteStreak?, nowMs: Long): Boolean =
        streak != null &&
            (streak.fixes >= OFF_ROUTE_CONFIRM_FIXES || nowMs - streak.sinceMs >= OFF_ROUTE_CONFIRM_MS)

    /**
     * The drive-clock millis the rider has been stopped since, held by the
     * caller between fixes like [OffRouteStreak]; null while moving. A fix at
     * [speedMps] under [PARKED_SPEED_MPS] keeps [prevSinceMs] (or starts a run
     * at [nowMs]), anything faster ends the run. Re-evaluating the same fix
     * keeps the same answer, so no fix key is needed.
     */
    fun trackStopped(prevSinceMs: Long?, speedMps: Double, nowMs: Long): Long? =
        if (speedMps >= PARKED_SPEED_MPS) null else prevSinceMs ?: nowMs

    /**
     * Where the rider is relative to a session's destination, for [decide]'s
     * second way to arrive (#1011): [straightLineMeters] from the destination
     * point itself, and stopped since [stoppedSinceMs] ([trackStopped]; null
     * while moving).
     */
    data class ToDestination(val straightLineMeters: Double, val stoppedSinceMs: Long?)

    /** Whether a rider at [to] has stopped near the destination long enough to
     *  have arrived: [PARKED_ARRIVE_MS] inside [PARKED_ARRIVE_METERS]. */
    fun parkedAtDestination(to: ToDestination, nowMs: Long): Boolean =
        to.straightLineMeters <= PARKED_ARRIVE_METERS &&
            to.stoppedSinceMs != null &&
            nowMs - to.stoppedSinceMs >= PARKED_ARRIVE_MS

    /**
     * The caller's record of reroute requests in the current off-route
     * episode (#1010), held between fixes like [OffRouteStreak].
     *
     * [lastMs] is the drive clock at the newest request (0 before the first,
     * which [decide] treats as long ago). [failures] counts requests in this
     * episode that came back without a route; it sets [rerouteCooldownMs] and
     * mutes "Rerouting" after the first attempt ([announce]). [failureText] is
     * the newest failure in rider words, for the banner; null until one fails.
     *
     * An episode ends when a fix is back on route ([afterFix]), a request
     * succeeds ([succeeded]) or navigation stops ([endEpisode]); [lastMs]
     * survives, so the cooldown still runs from the last request.
     */
    data class RerouteAttempts(
        val lastMs: Long = 0L,
        val failures: Int = 0,
        val failureText: String? = null,
    ) {
        /** Speak "Rerouting" for this request: only the first of an episode,
         *  so an offline rider is not told it every retry. */
        val announce: Boolean get() = failures == 0

        /** A request went out at [nowMs]. */
        fun started(nowMs: Long): RerouteAttempts = copy(lastMs = nowMs)

        /** The request came back without a route; [text] says why. */
        fun failed(text: String): RerouteAttempts = copy(failures = failures + 1, failureText = text)

        /** A fresh route arrived: the episode is over. */
        fun succeeded(): RerouteAttempts = endEpisode()

        /** The next record after a fix whose [trackOffRoute] result is
         *  [offRoute]: the episode ends once a fix is back on route. */
        fun afterFix(offRoute: OffRouteStreak?): RerouteAttempts = if (offRoute == null) endEpisode() else this

        /** Back to no failures, keeping [lastMs]. */
        fun endEpisode(): RerouteAttempts =
            if (failures == 0 && failureText == null) this else RerouteAttempts(lastMs = lastMs)
    }

    /** Gap before the next reroute request after [failures] failed ones in a
     *  row: [REROUTE_COOLDOWN_MS], doubled per failure, capped at
     *  [REROUTE_MAX_COOLDOWN_MS]. */
    fun rerouteCooldownMs(failures: Int): Long =
        (REROUTE_COOLDOWN_MS shl failures.coerceIn(0, MAX_BACKOFF_SHIFT)).coerceAtMost(REROUTE_MAX_COOLDOWN_MS)

    /** Enough doublings to pass any sane cap without overflowing the shift. */
    private const val MAX_BACKOFF_SHIFT = 8

    sealed interface Decision {
        /** Keep following the line that is already drawn. */
        data object Continue : Decision
        /** Arrived: end the session. */
        data object Arrived : Decision
        /** Confirmed off route and out of cooldown ([rerouteCooldownMs]): fetch
         *  a fresh route to the destination. */
        data object Reroute : Decision
    }

    /**
     * [destination] is null for a round trip, which has nothing to arrive at
     * and nothing to reroute to. The phone passes null when it has no
     * destination; the car's destination is a constructor parameter and so
     * always present.
     *
     * Two ways to arrive: within [ARRIVE_METERS] of the route's end and still
     * on the line, or parked near the destination ([parkedAtDestination],
     * #1011) - the end of the line is where the router snapped the
     * destination to a road, which is often not where the rider stops.
     *
     * [stopsAhead] is true while a planned route still has a stop to ride
     * through (#736): no arrival until the last one is passed. The phone reads
     * remaining distance off a forward-only snap on such a line, so a route
     * that ends where it starts does not open near its end; but a snap that
     * lost the rider (a gap, the screen recreated) searches onward and can
     * land on the way back, and remaining distance alone would then arrive
     * before the stop. The car doesn't ride via stops and passes false.
     *
     * [offRoute] is the caller's [trackOffRoute] result *for this same fix*: a
     * reroute needs it confirmed ([offRouteConfirmed]), not one fix past the
     * bound (#1008).
     *
     * [attempts] is the caller's [RerouteAttempts]: its [RerouteAttempts.lastMs]
     * and [nowMs] are drive-clock millis - the caller owns the clock, which is
     * what keeps this testable - and its failure count sets the cooldown.
     *
     * Arrival is tested first, matching both call sites. For the end-of-line
     * arrival on distance alone the order cannot change an outcome: it needs
     * [NavEngine.Progress.offRouteMeters] under [OFF_ROUTE_METERS] and a
     * distance streak needs its newest fix (this one) past it. A heading
     * streak (#1009) can sit inside the bound, and then the order decides: a
     * rider within [ARRIVE_METERS] of the end and on the line has arrived,
     * whichever way they are pointing as they pull in. A parked arrival can be
     * off the line - a car park beside the road - and there the order is
     * deliberate too: a rider stopped by the destination has arrived, and a
     * fresh route to a point 100 m away is no use to them.
     *
     * Seven parameters, one over detekt's bound: each is an independent input
     * the caller already holds, and bundling [offRoute], [rerouting] and
     * [attempts] into a holder would only rename the coupling (§8.4).
     * [ToDestination] is not that: it replaced a `hasDestination` flag whose
     * only meaning was "these values exist", so the parked arrival came in
     * without an eighth. The state stays with the caller so this stays pure,
     * as [snapToRoute] does.
     */
    @Suppress("LongParameterList")
    fun decide(
        progress: NavEngine.Progress,
        destination: ToDestination?,
        stopsAhead: Boolean,
        offRoute: OffRouteStreak?,
        rerouting: Boolean,
        attempts: RerouteAttempts,
        nowMs: Long,
    ): Decision {
        if (destination == null) return Decision.Continue
        val atEndOfLine = progress.remainingMeters < ARRIVE_METERS &&
            progress.offRouteMeters < OFF_ROUTE_METERS
        if (!stopsAhead && (atEndOfLine || parkedAtDestination(destination, nowMs))) {
            return Decision.Arrived
        }
        if (offRouteConfirmed(offRoute, nowMs) &&
            !rerouting &&
            nowMs - attempts.lastMs > rerouteCooldownMs(attempts.failures)
        ) {
            return Decision.Reroute
        }
        return Decision.Continue
    }
}

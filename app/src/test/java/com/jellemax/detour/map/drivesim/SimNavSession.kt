package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.HeadingHint
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.map.NavPolicy
import com.jellemax.detour.ui.MapScreenState
import com.jellemax.detour.ui.SpinResult
import com.jellemax.detour.ui.progressOn

/** One fix as the app receives it. */
internal data class SimFix(val pos: LatLon, val courseDeg: Float?, val speedMps: Double, val accuracyM: Double)

/** What only the bench knows about a fix, for the transcript: metres ridden,
 *  metres along the first route (null when unknown), and from the destination. */
internal data class SimTruth(val alongMeters: Double, val routeMeters: Double?, val fromDestMeters: Double)

/** The answer to a reroute request, [delayS] after it: 0 is within the same fix.
 *  [rereadsFix]: the new route is first read against the fix already in hand,
 *  rather than the next one (only with `rerunOnNewRoute`). [afterFix]: a delayed
 *  answer lands once the fix of its second was read on the old route, not before. */
internal data class SimAnswer(
    val route: RouteResult?,
    val delayS: Long = 0L,
    val rereadsFix: Boolean = true,
    val afterFix: Boolean = false,
)

/**
 * A navigation session run headless: the phone's per-fix loop
 * (`ui/MapNavigation.kt`, `MapNavigationSession`) for an A→B route with no
 * planned stops, with the I/O taken out — speech is recorded, and the reroute
 * request is [reroute].
 *
 * What it runs: the app's own `progressOn` (`ui/MapNavigation.kt`) on a
 * [MapScreenState], which places the rider forward only
 * (`NavEngine.progressAlong` on `MapScreenState.followRoute`) and gives the
 * windowed snap the heading check reads; then [NavPolicy.trackOffRoute],
 * [NavPolicy.trackStopped], [NavAnnouncer.onProgress] and [NavPolicy.decide],
 * in that order, on the drive clock. If that loop changes, this has to follow —
 * the bench tests the shared rules, not a copy of them, but the order they are
 * called in is copied here.
 *
 * Not mirrored: planned via stops, and the marker's per-frame snap.
 */
internal class SimNavSession(
    private val trip: SimTrip,
    /** The phone's loop is also keyed on the route, so a new one is read against
     *  the fix already in hand. Off for the golden drives, which predate it. */
    private val rerunOnNewRoute: Boolean = false,
    /** The drive clock at the fix received at a second. */
    private val clockMs: (t: Long) -> Long = { CLOCK_START_MS + it * MS_PER_S },
    private val reroute: (pos: LatLon, heading: HeadingHint?) -> SimAnswer,
) {
    private val announcer = NavAnnouncer()
    private val events = mutableListOf<SimEvent>()
    private val routes = mutableListOf(trip.route)
    private var fixes = 0

    private var current = trip.route
    private val screen = MapScreenState(SpinResult(trip.destination, route = trip.route, navigating = true), null)
    private var offRoute: NavPolicy.OffRouteStreak? = null
    private var stoppedSince: Long? = null
    private var attempts = NavPolicy.RerouteAttempts()
    private var shown = false
    private var banner: NavInstruction? = null

    private var lastFix: Pair<SimFix, SimTruth>? = null

    /** The off-route streak's key for the fix being read: a fix read again keeps its own. */
    private var fixKey = 0L

    /** A reroute asked for and not answered yet: when it lands, and with what. */
    private var pending: Pair<Long, SimAnswer>? = null

    fun result(): SimRun = SimRun(events, fixes, routes)

    /** The fix received at second [t]; true once the session arrived. */
    fun onFix(t: Long, fix: SimFix, truth: SimTruth): Boolean {
        fixes++
        if (land(t, truth) { (due, answer) -> t > due || t == due && !answer.afterFix }) return true
        lastFix = fix to truth
        fixKey = t
        return run(t, fix, truth) || land(t, truth) { (due, _) -> t >= due }
    }

    /** Takes the answer in flight if it [isDue]; true once the session arrived.
     *  It landed between fixes, so the phone reads the last one again. */
    private fun land(t: Long, truth: SimTruth, isDue: (Pair<Long, SimAnswer>) -> Boolean): Boolean {
        val answer = pending?.takeIf(isDue)?.second ?: return false
        answered(t, answer.route, truth)
        val last = lastFix.takeIf { rerunOnNewRoute && answer.route != null && answer.rereadsFix }
        return last != null && run(t, last.first, last.second)
    }

    /** One pass of the loop over [fix]. */
    private fun run(t: Long, fix: SimFix, truth: SimTruth): Boolean {
        val now = clockMs(t)
        val (progress, along) = progressOn(screen, current, fix.pos) ?: return false
        val headingOff = NavPolicy.headingOffRoute(fix.courseDeg, fix.speedMps, current.polyline, fix.pos, along)
        offRoute = NavPolicy.trackOffRoute(offRoute, progress.offRouteMeters, fix.accuracyM, headingOff, fixKey, now)
        showOffRoute(t, NavPolicy.offRouteConfirmed(offRoute, now), truth)
        progress.nextInstruction?.takeIf { it != banner }?.let {
            banner = it
            events += SimEvent.Banner(t, it, progress.distanceToTurnMeters, truth.alongMeters)
        }
        stoppedSince = NavPolicy.trackStopped(stoppedSince, fix.speedMps, now)
        attempts = attempts.afterFix(offRoute)

        announcer.onProgress(progress, fix.speedMps)?.let { text ->
            events += SimEvent.Spoken(t, text, progress.nextInstruction,
                trueMetersToTurn(progress.nextInstruction, truth), fix.speedMps)
        }

        val toDest = NavPolicy.ToDestination(RoadRoulette.distanceMeters(fix.pos, trip.destination), stoppedSince)
        return when (NavPolicy.decide(progress, toDest, false, offRoute, pending != null, attempts, now)) {
            NavPolicy.Decision.Arrived -> {
                events += SimEvent.Arrived(t, truth.fromDestMeters)
                true
            }
            NavPolicy.Decision.Reroute -> {
                val reread = request(t, now, fix, truth)
                reread && rerunOnNewRoute && run(t, fix, truth)
            }
            NavPolicy.Decision.Continue -> false
        }
    }

    private fun showOffRoute(t: Long, nowShown: Boolean, truth: SimTruth) {
        if (nowShown == shown) return
        shown = nowShown
        events += if (nowShown) SimEvent.OffRouteShown(t, truth.alongMeters)
        else SimEvent.OffRouteCleared(t, truth.alongMeters)
    }

    /** How far the rider truly is from [ins]'s turn; null off the first route,
     *  the only one with a ground truth. */
    private fun trueMetersToTurn(ins: NavInstruction?, truth: SimTruth): Double? {
        val path = trip.routePath ?: return null
        val at = truth.routeMeters ?: return null
        return if (ins != null && current === trip.route) path.cum[ins.startIndex] - at else null
    }

    /** True when the answer came at once and the fix is to be read against it. */
    private fun request(t: Long, now: Long, fix: SimFix, truth: SimTruth): Boolean {
        if (attempts.announce) events += SimEvent.Spoken(t, announcer.rerouting(), null, null, fix.speedMps)
        events += SimEvent.RerouteRequested(t)
        attempts = attempts.started(now)
        val answer = reroute(fix.pos, NavPolicy.headingHint(fix.courseDeg, fix.speedMps))
        if (answer.delayS > 0L) {
            pending = t + answer.delayS to answer
            return false
        }
        answered(t, answer.route, truth)
        return answer.route != null && answer.rereadsFix
    }

    private fun answered(t: Long, fresh: RouteResult?, truth: SimTruth) {
        pending = null
        if (fresh != null) {
            current = fresh
            screen.route = fresh
            routes += fresh
            attempts = attempts.succeeded()
            announcer.routeChanged()
        } else {
            attempts = attempts.failed("No route")
        }
        events += SimEvent.Rerouted(t, truth.alongMeters, fresh != null)
    }

    private companion object {
        const val MS_PER_S = 1_000L

        /** The drive clock at the first fix: well past zero, as a real one is,
         *  so the first reroute is not held by a cooldown from "time 0". */
        const val CLOCK_START_MS = 10_000_000L
    }
}

package com.jellemax.detour.map

import com.jellemax.detour.data.HeadingHint
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.ViaStops
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers [NavPolicy.decide] - the arrival and reroute rules the phone map and
 * the Android Auto screen share. Getting `<` versus `<=` wrong here means
 * either arriving a street early or never arriving at all, and until this file
 * neither surface had a test: both carried their own copy of the arithmetic.
 * No Android APIs involved, so no emulator/Robolectric needed.
 */
class NavPolicyTest {

    /** Only the two fields [NavPolicy.decide] reads carry meaning here; the rest
     *  are whatever a Progress needs in order to exist. */
    private fun progress(remainingMeters: Double, offRouteMeters: Double) = NavEngine.Progress(
        offRouteMeters = offRouteMeters,
        snappedAt = LatLon(50.0, 3.0),
        segmentBearingDeg = null,
        nextInstruction = null,
        distanceToTurnMeters = remainingMeters,
        remainingMeters = remainingMeters,
        routeMeters = 10_000.0,
        remainingTimeMs = null,
        speedLimitKmh = null,
    )

    /** The streak a caller holds after this fix, given it was already
     *  [NavPolicy.OFF_ROUTE_CONFIRM_FIXES] fixes off route: the rules below are
     *  about the bound and the cooldown, not about confirming (#1008), so they
     *  see a confirmed run whenever this fix is itself off route. */
    private fun streakAfter(offRouteMeters: Double, nowMs: Long) = NavPolicy.trackOffRoute(
        prev = NavPolicy.OffRouteStreak(NavPolicy.OFF_ROUTE_CONFIRM_FIXES, sinceMs = nowMs, lastFixKey = 0L),
        offRouteMeters = offRouteMeters,
        accuracyMeters = 5.0,
        headingOff = false,
        fixKey = 1L,
        nowMs = nowMs,
    )

    /** A destination the rider is far from and moving towards: the parked
     *  arrival (#1011) stays out of the rules that aren't about it. */
    private val enRoute = NavPolicy.ToDestination(straightLineMeters = 5_000.0, stoppedSinceMs = null)

    private fun decide(
        remainingMeters: Double,
        offRouteMeters: Double,
        destination: NavPolicy.ToDestination? = enRoute,
        rerouting: Boolean = false,
        attempts: NavPolicy.RerouteAttempts = NavPolicy.RerouteAttempts(),
        nowMs: Long = 1_000_000L,
    ) = NavPolicy.decide(
        progress = progress(remainingMeters, offRouteMeters),
        destination = destination,
        stopsAhead = false,
        offRoute = streakAfter(offRouteMeters, nowMs),
        rerouting = rerouting,
        attempts = attempts,
        nowMs = nowMs,
    )

    @Test
    fun arrivesWhenCloseToTheEndAndStillOnTheLine() {
        assertEquals(NavPolicy.Decision.Arrived, decide(remainingMeters = 10.0, offRouteMeters = 5.0))
    }

    /** #736: a planned route that ends where it starts snaps the first fix onto
     *  its last segment, a few metres from the end. With a stop still ahead
     *  that is not an arrival. */
    @Test
    fun doesNotArriveWithAStopStillAhead() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decideWithStopAhead(remainingMeters = 10.0, offRouteMeters = 5.0),
        )
    }

    /** The helper's other defaults, with a planned stop still ahead (#736). */
    private fun decideWithStopAhead(remainingMeters: Double, offRouteMeters: Double) = NavPolicy.decide(
        progress = progress(remainingMeters, offRouteMeters),
        destination = enRoute,
        stopsAhead = true,
        offRoute = streakAfter(offRouteMeters, 1_000_000L),
        rerouting = false,
        attempts = NavPolicy.RerouteAttempts(),
        nowMs = 1_000_000L,
    )

    /** A stop ahead holds arrival only; leaving the line still reroutes. */
    @Test
    fun reroutesWithAStopStillAhead() {
        assertEquals(
            NavPolicy.Decision.Reroute,
            decideWithStopAhead(remainingMeters = 10.0, offRouteMeters = 200.0),
        )
    }

    /** Arrival needs *both* bounds. Ten metres of route left while 200 m off the
     *  line is a parallel road, not a destination - and it is a reroute. */
    @Test
    fun doesNotArriveWhileOffTheLine() {
        assertEquals(NavPolicy.Decision.Reroute, decide(remainingMeters = 10.0, offRouteMeters = 200.0))
    }

    @Test
    fun doesNotArriveWhileStillFarFromTheEnd() {
        assertEquals(NavPolicy.Decision.Continue, decide(remainingMeters = 500.0, offRouteMeters = 5.0))
    }

    /** A round trip has no destination: it ends back where it started, and
     *  rerouting one would change the whole ride. Neither rule may fire however
     *  close the end of the line is. */
    @Test
    fun neverArrivesOrReroutesWithoutADestination() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 1.0, offRouteMeters = 1.0, destination = null),
        )
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 5_000.0, offRouteMeters = 500.0, destination = null),
        )
    }

    /** The boundary, stated: exactly [NavPolicy.ARRIVE_METERS] remaining does
     *  not arrive, because the test is `<`. */
    @Test
    fun exactlyTheArrivalRadiusDoesNotArrive() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = NavPolicy.ARRIVE_METERS, offRouteMeters = 5.0),
        )
        assertEquals(
            NavPolicy.Decision.Arrived,
            decide(remainingMeters = NavPolicy.ARRIVE_METERS - 0.01, offRouteMeters = 5.0),
        )
    }

    /** Exactly on the off-route bound is a dead band by construction: arrival
     *  needs `offRouteMeters <` it and a reroute needs `>` it, so 60.0 exactly
     *  does neither. Pinned because collapsing the two comparisons into one
     *  would look like a tidy-up and would change what happens at the bound. */
    @Test
    fun exactlyTheOffRouteBoundNeitherArrivesNorReroutes() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 10.0, offRouteMeters = NavPolicy.OFF_ROUTE_METERS),
        )
    }

    @Test
    fun reroutesOncePastTheOffRouteBound() {
        assertEquals(
            NavPolicy.Decision.Reroute,
            decide(remainingMeters = 2_000.0, offRouteMeters = NavPolicy.OFF_ROUTE_METERS + 0.01),
        )
    }

    /** A request already in flight is not asked for again. Both call sites clear
     *  the flag in a `finally`, so a failed reroute re-arms on the next fix -
     *  gated from then on only by the cooldown. */
    @Test
    fun doesNotRerouteWhileOneIsInFlight() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 2_000.0, offRouteMeters = 300.0, rerouting = true),
        )
    }

    @Test
    fun respectsTheRerouteCooldown() {
        val last = 1_000_000L
        val once = NavPolicy.RerouteAttempts(lastMs = last)
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(2_000.0, 300.0, attempts = once, nowMs = last + NavPolicy.REROUTE_COOLDOWN_MS),
        )
        assertEquals(
            NavPolicy.Decision.Reroute,
            decide(2_000.0, 300.0, attempts = once, nowMs = last + NavPolicy.REROUTE_COOLDOWN_MS + 1),
        )
    }

    /** Both call sites start `RerouteAttempts.lastMs` at 0 (`MapScreen.kt:228`,
     *  `car/NavScreen.kt:112`), so the first reroute of a session must not be
     *  held off by a cooldown measured from the epoch. */
    @Test
    fun theFirstRerouteOfASessionIsNotBlocked() {
        assertEquals(
            NavPolicy.Decision.Reroute,
            decide(2_000.0, 300.0, nowMs = 1_700_000_000_000L),
        )
    }

    /** The band the marker and the camera read. Entering needs the rider
     *  properly on the line; leaving needs them properly off it, and the upper
     *  bound is [NavPolicy.decide]'s, so the snap is dropped no later than the
     *  reroute that replaces the line it was taken from. */
    @Test
    fun theSnapBandTakesTheRouteLateAndGivesItUpLate() {
        // Not yet snapped: the enter bound governs, and the gap between the two
        // thresholds is where a single-threshold test would have flipped.
        assertTrue(NavPolicy.snapToRoute(NavPolicy.ARRIVE_METERS, wasSnapped = false))
        assertFalse(NavPolicy.snapToRoute(NavPolicy.ARRIVE_METERS + 0.1, wasSnapped = false))
        assertFalse(NavPolicy.snapToRoute(50.0, wasSnapped = false))
        // Already snapped: the same 50 m keeps it, and only the reroute bound
        // gives it up.
        assertTrue(NavPolicy.snapToRoute(50.0, wasSnapped = true))
        assertTrue(NavPolicy.snapToRoute(NavPolicy.OFF_ROUTE_METERS, wasSnapped = true))
        assertFalse(NavPolicy.snapToRoute(NavPolicy.OFF_ROUTE_METERS + 0.1, wasSnapped = true))
    }

    /** The band exists so a fix parked on one threshold cannot flip the answer
     *  fix after fix. Sitting anywhere inside it, the answer is whatever it
     *  already was — which is the whole point, and what a single bound could
     *  not give. */
    @Test
    fun aFixSittingInTheBandDoesNotFlipTheMarker() {
        val inBand = (NavPolicy.ARRIVE_METERS + NavPolicy.OFF_ROUTE_METERS) / 2.0
        assertTrue(NavPolicy.ARRIVE_METERS < NavPolicy.OFF_ROUTE_METERS)
        repeat(5) {
            assertFalse(NavPolicy.snapToRoute(inBand, wasSnapped = false))
            assertTrue(NavPolicy.snapToRoute(inBand, wasSnapped = true))
        }
    }

    /** The reroute heading penalty rises with speed: slow enough to stop and a
     *  genuine U-turn can still win; at 70/90-road speed the router only turns
     *  the rider around when there is no other way back to the line. */
    @Test
    fun rerouteHeadingPenaltyRisesWithSpeed() {
        // City crawl: modest penalty.
        assertEquals(120, NavPolicy.rerouteHeadingPenaltySec(5.0))
        // ~50 km/h arterial: GraphHopper's own default.
        assertEquals(300, NavPolicy.rerouteHeadingPenaltySec(13.0))
        // ~70 km/h and up: turn-arounds effectively forbidden.
        assertEquals(1200, NavPolicy.rerouteHeadingPenaltySec(20.0))
        // Monotonic, and the boundaries are on the lower tier (`<`).
        assertEquals(120, NavPolicy.rerouteHeadingPenaltySec(0.0))
        assertEquals(300, NavPolicy.rerouteHeadingPenaltySec(8.0))
        assertEquals(1200, NavPolicy.rerouteHeadingPenaltySec(17.0))
    }

    /** A hint needs a course and real movement: parked or before GPS has a
     *  course, the request goes out bare (#719, same guard as the reroute). */
    @Test
    fun headingHintNeedsCourseAndSpeed() {
        assertEquals(HeadingHint(90.0, 1200), NavPolicy.headingHint(90f, 25.0))
        assertEquals(HeadingHint(270.0, 120), NavPolicy.headingHint(270f, 2.0))
        assertNull(NavPolicy.headingHint(90f, 1.9))
        assertNull(NavPolicy.headingHint(null, 25.0))
    }

    /** Start is pressed whenever, and lastFix is never cleared: a course from a
     *  fix past the age bound must not steer the first route. */
    @Test
    fun startHeadingHintDropsStaleFix() {
        val bound = NavPolicy.START_HEADING_MAX_AGE_MS
        assertEquals(HeadingHint(45.0, 1200), NavPolicy.startHeadingHint(45f, 30.0, fixAgeMs = 500))
        assertEquals(HeadingHint(45.0, 1200), NavPolicy.startHeadingHint(45f, 30.0, fixAgeMs = bound))
        assertNull(NavPolicy.startHeadingHint(45f, 30.0, fixAgeMs = bound + 1))
        assertNull(NavPolicy.startHeadingHint(45f, 0.5, fixAgeMs = 500))
    }

    // ---- #1008: one inaccurate fix must not reroute ------------------------

    /** Runs fixes one second apart through [NavPolicy.trackOffRoute] and
     *  [NavPolicy.decide] as a caller does, and returns each decision. */
    private fun ride(vararg fixes: Pair<Double, Double>, stepMs: Long = 1_000L): List<NavPolicy.Decision> {
        var streak: NavPolicy.OffRouteStreak? = null
        return fixes.mapIndexed { i, (offRouteMeters, accuracyMeters) ->
            val now = 1_000_000L + i * stepMs
            streak = NavPolicy.trackOffRoute(
                streak, offRouteMeters, accuracyMeters, headingOff = false, fixKey = i.toLong(), nowMs = now)
            NavPolicy.decide(
                progress = progress(2_000.0, offRouteMeters),
                destination = enRoute,
                stopsAhead = false,
                offRoute = streak,
                rerouting = false,
                attempts = NavPolicy.RerouteAttempts(),
                nowMs = now,
            )
        }
    }

    /** The issue's case: a straight road, one 90 m multipath jump. */
    @Test
    fun oneOutlierOnAStraightRoadDoesNotReroute() {
        val decisions = ride(3.0 to 5.0, 4.0 to 5.0, 90.0 to 10.0, 3.0 to 5.0, 5.0 to 5.0, 2.0 to 5.0)
        assertTrue(decisions.all { it == NavPolicy.Decision.Continue })
    }

    /** Two outliers in a row are still short of the three-fix bar. */
    @Test
    fun twoOffFixesInARowDoNotReroute() {
        val decisions = ride(90.0 to 10.0, 95.0 to 10.0, 3.0 to 5.0)
        assertTrue(decisions.all { it == NavPolicy.Decision.Continue })
    }

    @Test
    fun theThirdConsecutiveOffFixReroutes() {
        assertEquals(
            listOf(NavPolicy.Decision.Continue, NavPolicy.Decision.Continue, NavPolicy.Decision.Reroute),
            ride(90.0 to 10.0, 120.0 to 10.0, 150.0 to 10.0),
        )
    }

    /** A sparse fix stream: two fixes [NavPolicy.OFF_ROUTE_CONFIRM_MS] apart
     *  confirm it on time rather than on count. */
    @Test
    fun fourSecondsOffRouteRerouteOnFewerFixes() {
        assertEquals(
            listOf(NavPolicy.Decision.Continue, NavPolicy.Decision.Reroute),
            ride(90.0 to 10.0, 120.0 to 10.0, stepMs = NavPolicy.OFF_ROUTE_CONFIRM_MS),
        )
    }

    /** A fix 80 m off that itself claims ±80 m is inside its own error. */
    @Test
    fun aFixWithinItsOwnAccuracyIsNotOffRoute() {
        fun first(offRouteMeters: Double, accuracyMeters: Double) =
            NavPolicy.trackOffRoute(null, offRouteMeters, accuracyMeters, headingOff = false, fixKey = 1L, nowMs = 0L)
        assertNull(first(offRouteMeters = 80.0, accuracyMeters = 80.0))
        assertNull(first(offRouteMeters = 120.0, accuracyMeters = 80.0))
        assertEquals(1, first(offRouteMeters = 121.0, accuracyMeters = 80.0)?.fixes)
        // Accurate fixes keep the fixed bound.
        assertNull(first(NavPolicy.OFF_ROUTE_METERS, accuracyMeters = 3.0))
    }

    /** The phone's effect also restarts on a new route with the same fix; that
     *  must not count as a second fix. */
    @Test
    fun theSameFixSeenTwiceCountsOnce() {
        val first = NavPolicy.trackOffRoute(null, 90.0, 10.0, headingOff = false, fixKey = 7L, nowMs = 0L)
        val again = NavPolicy.trackOffRoute(first, 90.0, 10.0, headingOff = false, fixKey = 7L, nowMs = 10L)
        assertEquals(first, again)
        assertFalse(NavPolicy.offRouteConfirmed(NavPolicy.trackOffRoute(again, 90.0, 10.0, false, 8L, 20L), 20L))
    }

    // ---- #1011: parked short of the destination ----------------------------

    private val now = 1_000_000L

    /** Stopped [stoppedMs] on the drive clock, [meters] straight-line from the destination. */
    private fun parked(meters: Double, stoppedMs: Long) =
        NavPolicy.ToDestination(straightLineMeters = meters, stoppedSinceMs = now - stoppedMs)

    /** The issue's case: stopped in the car park 60 m short of the route's end,
     *  80 m from the shop itself. The end-of-line rule never fires there. */
    @Test
    fun arrivesWhenParkedNearTheDestination() {
        assertEquals(
            NavPolicy.Decision.Arrived,
            decide(remainingMeters = 60.0, offRouteMeters = 20.0, destination = parked(80.0, 15_000L)),
        )
    }

    /** Off the line in a car park beside the road: arriving beats asking for
     *  a fresh route to a point 100 m away. */
    @Test
    fun parkedArrivalWinsOverAConfirmedReroute() {
        assertEquals(
            NavPolicy.Decision.Arrived,
            decide(remainingMeters = 60.0, offRouteMeters = 120.0, destination = parked(100.0, 20_000L)),
        )
    }

    /** A red light or a give-way near the destination is shorter than the wait. */
    @Test
    fun aShortStopNearTheDestinationDoesNotArrive() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 60.0, offRouteMeters = 20.0, destination = parked(80.0, 14_999L)),
        )
    }

    /** Stopped for a long time, but further than [NavPolicy.PARKED_ARRIVE_METERS]
     *  from the destination itself: a jam, not an arrival. */
    @Test
    fun aLongStopFarFromTheDestinationDoesNotArrive() {
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(remainingMeters = 60.0, offRouteMeters = 20.0, destination = parked(150.1, 600_000L)),
        )
        assertEquals(
            NavPolicy.Decision.Arrived,
            decide(remainingMeters = 60.0, offRouteMeters = 20.0, destination = parked(150.0, 15_000L)),
        )
    }

    /** #736 still holds: a planned stop ahead blocks the parked arrival too. */
    @Test
    fun parkedNearTheDestinationWithAStopAheadDoesNotArrive() {
        val decision = NavPolicy.decide(
            progress = progress(2_000.0, 5.0),
            destination = parked(50.0, 60_000L),
            stopsAhead = true,
            offRoute = null,
            rerouting = false,
            attempts = NavPolicy.RerouteAttempts(),
            nowMs = now,
        )
        assertEquals(NavPolicy.Decision.Continue, decision)
    }

    @Test
    fun trackStoppedStartsKeepsAndEndsARun() {
        assertNull(NavPolicy.trackStopped(prevSinceMs = null, speedMps = NavPolicy.PARKED_SPEED_MPS, nowMs = 10L))
        assertEquals(10L, NavPolicy.trackStopped(prevSinceMs = null, speedMps = 0.4, nowMs = 10L))
        assertEquals(10L, NavPolicy.trackStopped(prevSinceMs = 10L, speedMps = 1.0, nowMs = 9_000L))
        assertNull(NavPolicy.trackStopped(prevSinceMs = 10L, speedMps = 3.0, nowMs = 9_000L))
    }

    /** Creeping up to the bay and stopping, fix by fix, as a caller steps it. */
    @Test
    fun aRideIntoTheCarParkArrivesFifteenSecondsAfterStopping() {
        var since: Long? = null
        val speeds = listOf(8.0, 4.0, 2.0) + List(20) { 0.3 }
        val decisions = speeds.mapIndexed { i, speed ->
            val t = now + i * 1_000L
            since = NavPolicy.trackStopped(since, speed, t)
            NavPolicy.decide(
                progress = progress(70.0, 15.0),
                destination = NavPolicy.ToDestination(90.0, since),
                stopsAhead = false,
                offRoute = null,
                rerouting = false,
                attempts = NavPolicy.RerouteAttempts(),
                nowMs = t,
            )
        }
        // First stopped fix is index 3; 15 s later is index 18.
        assertEquals(18, decisions.indexOfFirst { it == NavPolicy.Decision.Arrived })
    }

    // --- #1010: offline, back off and stop saying "Rerouting" ---------------

    @Test
    fun cooldownDoublesPerFailureUpToAMinute() {
        assertEquals(
            listOf(15_000L, 30_000L, 60_000L, 60_000L, 60_000L),
            listOf(0, 1, 2, 3, 40).map(NavPolicy::rerouteCooldownMs),
        )
    }

    /** After two failures the next request waits 60 s, not 15 s. */
    @Test
    fun aFailedRerouteHoldsTheNextOneOffLonger() {
        val last = 1_000_000L
        val twice = NavPolicy.RerouteAttempts().started(last).failed("x").failed("x")
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(2_000.0, 300.0, attempts = twice, nowMs = last + NavPolicy.REROUTE_COOLDOWN_MS + 1),
        )
        assertEquals(
            NavPolicy.Decision.Continue,
            decide(2_000.0, 300.0, attempts = twice, nowMs = last + NavPolicy.REROUTE_MAX_COOLDOWN_MS),
        )
        assertEquals(
            NavPolicy.Decision.Reroute,
            decide(2_000.0, 300.0, attempts = twice, nowMs = last + NavPolicy.REROUTE_MAX_COOLDOWN_MS + 1),
        )
    }

    /** The issue's case, a rider off route with no signal: "Rerouting" is
     *  said on the first request and never on a retry. */
    @Test
    fun reroutingIsAnnouncedOncePerEpisode() {
        var attempts = NavPolicy.RerouteAttempts()
        val announced = (0 until 4).map {
            val say = attempts.announce
            attempts = attempts.started(it * 60_000L).failed("Can't reroute — no connection")
            say
        }
        assertEquals(listOf(true, false, false, false), announced)
        assertEquals("Can't reroute — no connection", attempts.failureText)
    }

    @Test
    fun backOnRouteEndsTheEpisodeButKeepsTheLastRequestTime() {
        val failed = NavPolicy.RerouteAttempts().started(5_000L).failed("x")
        val streak = NavPolicy.OffRouteStreak(fixes = 3, sinceMs = 0L, lastFixKey = 1L)
        assertEquals(failed, failed.afterFix(streak))
        val back = failed.afterFix(null)
        assertEquals(NavPolicy.RerouteAttempts(lastMs = 5_000L), back)
        assertTrue(back.announce)
    }

    @Test
    fun aFreshRouteEndsTheEpisode() {
        val ok = NavPolicy.RerouteAttempts().started(5_000L).failed("x").started(65_000L).succeeded()
        assertEquals(NavPolicy.RerouteAttempts(lastMs = 65_000L), ok)
        assertEquals(NavPolicy.REROUTE_COOLDOWN_MS, NavPolicy.rerouteCooldownMs(ok.failures))
    }

    // --- #1009: the wrong one of two roads side by side ----------------------

    @Test
    fun aCourseFarOffTheRoadAtSpeedIsHeadingOffRoute() {
        assertTrue(NavPolicy.headingOffRoute(courseDeg = 75f, speedMps = 20.0, routeBearingDeg = 10.0))
        assertFalse(NavPolicy.headingOffRoute(courseDeg = 65f, speedMps = 20.0, routeBearingDeg = 10.0))
    }

    /** 350° and 45° are 55° apart, not 305°. */
    @Test
    fun headingCompareWrapsAtNorth() {
        assertFalse(NavPolicy.headingOffRoute(courseDeg = 350f, speedMps = 20.0, routeBearingDeg = 45.0))
        assertTrue(NavPolicy.headingOffRoute(courseDeg = 350f, speedMps = 20.0, routeBearingDeg = 55.0))
        assertTrue(NavPolicy.headingOffRoute(courseDeg = 10f, speedMps = 20.0, routeBearingDeg = 190.0))
    }

    @Test
    fun noHeadingCallWhenSlowOrWithoutACourseOrABearing() {
        val slow = NavPolicy.HEADING_OFF_ROUTE_MIN_SPEED_MPS - 0.1
        assertFalse(NavPolicy.headingOffRoute(courseDeg = 180f, speedMps = slow, routeBearingDeg = 0.0))
        assertFalse(NavPolicy.headingOffRoute(courseDeg = null, speedMps = 20.0, routeBearingDeg = 0.0))
        assertFalse(NavPolicy.headingOffRoute(courseDeg = 180f, speedMps = 20.0, routeBearingDeg = null))
    }

    /** Runs fixes [offRouteMeters] from the line one second apart, each heading
     *  off route or not, through [NavPolicy.trackOffRoute] and [NavPolicy.decide]. */
    private fun rideHeading(
        vararg headingOff: Boolean,
        offRouteMeters: Double = 25.0,
        remainingMeters: Double = 2_000.0,
    ): List<NavPolicy.Decision> {
        var streak: NavPolicy.OffRouteStreak? = null
        return headingOff.mapIndexed { i, off ->
            val now = 1_000_000L + i * 1_000L
            streak = NavPolicy.trackOffRoute(streak, offRouteMeters, 5.0, off, fixKey = i.toLong(), nowMs = now)
            NavPolicy.decide(
                progress = progress(remainingMeters, offRouteMeters),
                destination = enRoute,
                stopsAhead = false,
                offRoute = streak,
                rerouting = false,
                attempts = NavPolicy.RerouteAttempts(),
                nowMs = now,
            )
        }
    }

    /** The issue's case: on the slip road 25 m from the motorway, inside the
     *  distance bound, three fixes pointing away from it reroute. */
    @Test
    fun threeFixesHeadingOffRerouteInsideTheDistanceBound() {
        assertEquals(
            listOf(NavPolicy.Decision.Continue, NavPolicy.Decision.Continue, NavPolicy.Decision.Reroute),
            rideHeading(true, true, true),
        )
    }

    /** One or two noisy courses are not a missed exit. */
    @Test
    fun aNoisyCourseOnRouteDoesNotReroute() {
        assertTrue(rideHeading(true, false, true, true, false, true).all { it == NavPolicy.Decision.Continue })
    }

    /** Pulling in at the destination, pointing anywhere, is an arrival. */
    @Test
    fun arrivalBeatsAHeadingStreak() {
        assertEquals(
            NavPolicy.Decision.Arrived,
            rideHeading(true, true, true, remainingMeters = 10.0, offRouteMeters = 5.0).last(),
        )
    }

    /** A straight road east, out to a U-turn and back on the same tarmac. */
    private val outAndBack = listOf(LatLon(52.0, 5.0), LatLon(52.0, 5.01), LatLon(52.0, 5.0))

    /** Fixes every [stepDeg] of longitude along [outAndBack] at 20 m/s, each
     *  snapped forward the way the car and the phone snap it, with the course
     *  the rider is actually on. Returns each fix's position, course and snap. */
    private fun rideOutAndBack(stepDeg: Double = 0.0003): List<Triple<LatLon, Float, NavEngine.Along>> {
        val east = generateSequence(5.0) { it + stepDeg }.takeWhile { it < 5.01 }.map { it to 90f }
        val west = generateSequence(5.01) { it - stepDeg }.takeWhile { it > 5.0 }.map { it to 270f }
        var ride: ViaStops.Ride? = null
        return (east + west).map { (lon, course) ->
            val pos = LatLon(52.0, lon)
            ride = ViaStops.follow(ride, outAndBack, emptyList(), pos, NavPolicy.OFF_ROUTE_METERS)
            Triple(pos, course, ride!!.along)
        }.toList()
    }

    /** The review's case: riding back along the road just ridden out is on
     *  route, though the forward snap keeps the outbound segment on the tie and
     *  its bearing is 180° from the rider's course for the whole return leg. */
    @Test
    fun anOnRouteUTurnAtSpeedIsNotHeadingOffRoute() {
        val fixes = rideOutAndBack()
        // The trap is real: the snap's own bearing alone calls the return leg off route.
        assertTrue(fixes.any { (_, course, along) -> NavPolicy.headingOffRoute(course, 20.0, along.bearingDeg) })
        var streak: NavPolicy.OffRouteStreak? = null
        fixes.forEachIndexed { i, (pos, course, along) ->
            val off = NavPolicy.headingOffRoute(course, 20.0, outAndBack, pos, along)
            assertFalse("fix $i at ${pos.lon} heading $course", off)
            streak = NavPolicy.trackOffRoute(streak, along.offRouteMeters, 5.0, off, i.toLong(), i * 1_000L)
            assertNull(streak)
        }
    }

    /**
     * Round 2's review case: a dense out-and-back, 40 vertices each way, with
     * 2 m of GPS noise and a few degrees of course noise. As a router draws
     * it, the way back is the other carriageway, 3 m over, with vertices of
     * its own, so a metre of noise on the way out can put the rider nearer
     * the return leg and settle the forward snap on it up to a window ahead.
     * The excuse must look that far, not just round the turn. Both ways round
     * the same road, 100 seeded rides each.
     */
    @Test
    fun aDenseNoisyOutAndBackNeverHeadsOffRoute() {
        for (east in listOf(true, false)) {
            for (seed in 0 until 100) {
                assertNull("east=$east seed $seed", firstHeadingOffOnOutAndBack(east, java.util.Random(seed.toLong())))
            }
        }
    }

    /** Rides [aDenseNoisyOutAndBackNeverHeadsOffRoute]'s road out and back
     *  with fixes every 10 m; the first fix called heading off route, or null. */
    private fun firstHeadingOffOnOutAndBack(east: Boolean, rng: java.util.Random): String? {
        val legMeters = 40 * DENSE_SPACING_DEG * METERS_PER_DEG_LON_52
        val carriagewayDeg = 3.0 / 111_320.0
        fun lon(fromStart: Double) =
            5.0 + (if (east) fromStart else legMeters - fromStart) / METERS_PER_DEG_LON_52
        val out = (0..40).map { LatLon(52.0, lon(it * legMeters / 40)) }
        val back = (39 downTo 0).map { LatLon(52.0 - carriagewayDeg, lon((it + 0.5) * legMeters / 40)) }
        val line = out + back
        val outCourse = if (east) 90f else 270f
        var ride: ViaStops.Ride? = null
        var meters = 0.0
        while (meters < 2 * legMeters - 20.0) {
            val outbound = meters < legMeters
            val pos = LatLon(
                (if (outbound) 52.0 else 52.0 - carriagewayDeg) + rng.nextGaussian() * 2.0 / 111_320.0,
                lon(if (outbound) meters else 2 * legMeters - meters) +
                    rng.nextGaussian() * 2.0 / METERS_PER_DEG_LON_52,
            )
            val course = ((if (outbound) outCourse else outCourse + 180f) +
                rng.nextGaussian().toFloat() * 3f + 360f) % 360f
            ride = ViaStops.follow(ride, line, emptyList(), pos, NavPolicy.OFF_ROUTE_METERS)
            if (NavPolicy.headingOffRoute(course, 20.0, line, pos, ride.along)) return "at ${meters.toInt()} m"
            meters += 10.0
        }
        return null
    }

    private companion object {
        /** ~25 m of longitude at 52° N. */
        const val DENSE_SPACING_DEG = 0.00036
        val METERS_PER_DEG_LON_52 = 111_320.0 * kotlin.math.cos(52.0 * kotlin.math.PI / 180.0)
    }

    /** The tie allowance does not hide a rider who has really turned off: 20 m
     *  north of the eastbound road, heading north, with only eastbound road ahead. */
    @Test
    fun aRiderTurnedOffBesideTheRoadIsStillHeadingOffRoute() {
        val line = listOf(LatLon(52.0, 5.0), LatLon(52.0, 5.005), LatLon(52.0, 5.01))
        val pos = LatLon(52.00018, 5.002)
        val along = NavEngine.advance(line, pos, null)
        assertTrue(NavPolicy.headingOffRoute(0f, 20.0, line, pos, along))
        assertFalse(NavPolicy.headingOffRoute(0f, 20.0, line, pos, null))
    }

    /** A segment matching the course excuses it only reversed or alongside: a
     *  rider snapped onto the northbound road after a corner, still heading
     *  east past the end of the eastbound one, is off. */
    @Test
    fun ridingStraightOnPastACornerIsStillHeadingOffRoute() {
        val line = listOf(LatLon(52.0, 5.0), LatLon(52.0, 5.005), LatLon(52.005, 5.005))
        val pos = LatLon(52.0, 5.0053)
        val onNorthbound = NavEngine.advance(line, pos, NavEngine.advance(line, LatLon(52.001, 5.005), null))
        assertEquals(1, onNorthbound.index)
        assertTrue(NavPolicy.headingOffRoute(90f, 20.0, line, pos, onNorthbound))
    }
}

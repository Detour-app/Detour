package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.map.NavPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * Whole navigation sessions run headless (T4 of docs/NAVIGATION_TEST_BENCH.md):
 * [NavEngine][com.jellemax.detour.data.NavEngine], [NavPolicy] and
 * [NavAnnouncer] together, over a synthetic route or a recorded one
 * ([GoldenRoute], testdata/nav/golden/), with a rider who obeys or
 * doesn't and a GPS receiver that is perfect or isn't.
 *
 * Each test states a property a rider would notice — a false "Rerouting", a
 * turn announced after it, an arrival that never comes — and the noisy ones
 * hold it over many seeds, so a regression that only bites one drive in
 * twenty still fails here. A failure prints the seed and the transcript.
 */
class DriveSimulationTest {

    private val enu = Enu(LatLon(50.85, 4.35))

    /** A town route with a right, a left and a slight right: 1.35 km at 50 km/h. */
    private fun town() = SyntheticRoute(enu).startOn("Main Street").cruise(TOWN_MPS)
        .heading(0.0).straight(400.0)
        .turn(90.0, "Turn right onto Station Street").straight(300.0)
        .turn(-90.0, "Turn left onto Church Road").straight(250.0)
        .turn(30.0, "Turn slight right onto Mill Lane").straight(400.0)

    private fun session(
        built: SyntheticRoute,
        rider: SimRider = SimRider(built.path().rounded(), TOWN_MPS),
        gps: GpsErrorModel = GpsErrorModel.PERFECT,
        seed: Long = 1L,
        destination: LatLon = built.end,
        reroute: (LatLon, com.jellemax.detour.data.HeadingHint?) -> com.jellemax.detour.data.RouteResult? =
            { _, _ -> null },
    ): SimRun = DriveSimulator(SimTrip(built.route(), destination, built.path()), rider, gps, seed, reroute).run()

    /** A recorded route, ridden with its corners rounded at the router's speed. */
    private fun session(golden: GoldenRoute, gps: GpsErrorModel, seed: Long): SimRun =
        DriveSimulator(golden.trip(), golden.rider(golden.path.rounded()), gps, seed).run(GOLDEN_MAX_SECONDS)

    private fun SimRun.describe(seed: Long) = "seed=$seed\n${transcript()}"

    @Test
    fun aPerfectRiderArrivesOnceWithoutEverBeingOffRoute() {
        val run = session(town())
        assertEquals(run.describe(1), 0, run.reroutes.size)
        assertEquals(run.describe(1), 0, run.offRouteShown.size)
        assertEquals(run.describe(1), 1, run.arrivals.size)
        assertTrue(run.describe(1), run.arrivals.single().metersFromDestination <= NavPolicy.ARRIVE_METERS)
    }

    @Test
    fun everyTurnGetsItsAtTheTurnPromptAtLeastTwoSecondsBeforeIt() {
        val run = session(town())
        val turns = town().route().instructions.filter { it.sign != 0 && it.sign != 4 }
        for (turn in turns) {
            val now = run.spoken.firstOrNull { it.instruction == turn && it.text == turn.text }
            assertTrue("no at-the-turn prompt for '${turn.text}'\n${run.transcript()}", now != null)
            val leadS = now!!.trueMetersToTurn!! / now.speedMps
            val lead = "%.1f".format(leadS)
            assertTrue("'${turn.text}' spoken $lead s before the turn\n${run.transcript()}", leadS >= 2.0)
        }
    }

    @Test
    fun everyTurnIsAnnouncedAheadInTimeToPrepare() {
        val run = session(town())
        val turns = town().route().instructions.filter { it.sign != 0 && it.sign != 4 }
        for (turn in turns) {
            val ahead = run.spoken.filter { it.instruction == turn && it.text.startsWith("In ") }
            val earliest = ahead.maxOfOrNull { it.trueMetersToTurn!! / it.speedMps } ?: 0.0
            assertTrue("'${turn.text}' first announced ${"%.1f".format(earliest)} s ahead\n${run.transcript()}",
                earliest >= NavAnnouncer.NEAR_SECONDS)
        }
    }

    /**
     * Prompts a rider would notice as wrong: one about a turn already passed
     * by more than 5 m, or one that goes back after the at-the-turn prompt
     * ("Turn right" twice, or "In 300 meters" after "Turn right"). Two prompts
     * with the same words at different phases ("In 200 meters" far and near
     * on a short leg) are not counted: that is the ladder, not a regression.
     */
    private fun latePrompts(run: SimRun): List<SimEvent.Spoken> {
        val atTurn = HashSet<Int>()
        return run.spoken.filter { e ->
            val ins = e.instruction ?: return@filter false
            if (ins.sign == 4) return@filter false
            val late = (e.trueMetersToTurn ?: 0.0) < -5.0 || ins.startIndex in atTurn
            if (!e.text.startsWith("In ")) atTurn += ins.startIndex
            late
        }
    }

    @Test
    fun withAGoodReceiverNoTurnIsAnnouncedAfterItIsPassed() {
        for (seed in SEEDS) {
            val run = session(town(), gps = GpsErrorModel.GOOD, seed = seed)
            assertTrue("late: ${latePrompts(run).map { it.text }}\n${run.describe(seed)}", latePrompts(run).isEmpty())
        }
    }

    /**
     * Near a corner the global snap flips between the road before it and the
     * road after it. Before #1199 [NavAnnouncer] restarted its once-per-phase
     * latch on every change of instruction, so the flip back re-spoke "Turn
     * right onto Station Street" after the turn, and the next turn's first
     * prompt twice: 1 of 200 drives on [GpsErrorModel.GOOD], 15 on
     * [GpsErrorModel.OPEN_SKY], 81 on [GpsErrorModel.URBAN].
     */
    @Test
    fun withATypicalPhoneNoTurnIsAnnouncedAfterItIsPassed() {
        for (seed in 1L..200L) {
            val run = session(town(), gps = GpsErrorModel.OPEN_SKY, seed = seed)
            assertTrue("late: ${latePrompts(run).map { it.text }}\n${run.describe(seed)}", latePrompts(run).isEmpty())
        }
    }

    /** The same two properties on real GraphHopper routes: roundabouts,
     *  motorway exits, forks, a stop with a U-turn, long sparse roads. */
    @Test
    fun onEveryRecordedRouteAGoodReceiverNeitherReroutesNorAnnouncesLate() {
        for (golden in GoldenRoute.all()) {
            for (seed in GOLDEN_SEEDS) {
                val run = session(golden, GpsErrorModel.GOOD, seed)
                val why = "${golden.name} ${run.describe(seed)}"
                assertTrue("late: ${latePrompts(run).map { it.text }}\n$why", latePrompts(run).isEmpty())
                assertEquals("false reroute\n$why", 0, run.reroutes.size)
                assertEquals("never arrived\n$why", 1, run.arrivals.size)
            }
        }
    }

    @Test
    fun noiseNeverReroutesARiderWhoStaysOnTheRoute() {
        for (seed in 1L..200L) {
            val run = session(town(), gps = GpsErrorModel.OPEN_SKY, seed = seed)
            assertEquals("false reroute\n${run.describe(seed)}", 0, run.reroutes.size)
            assertEquals("never arrived\n${run.describe(seed)}", 1, run.arrivals.size)
        }
    }

    /** The route turns right at 400 m; the rider turns left. */
    @Test
    fun aWrongTurnIsReroutedWithinFiftyMetresOfTheJunction() {
        val ridden = SyntheticRoute(enu).heading(0.0).straight(400.0).turn(-90.0, "x").straight(600.0)
        val path = ridden.path().rounded()
        for (seed in SEEDS) {
            val run = session(town(), SimRider(path, TOWN_MPS), GpsErrorModel.OPEN_SKY, seed,
                reroute = { pos, _ -> DriveSimulator.routeAlong(path, path.nearestS(pos)) })
            val first = run.reroutes.firstOrNull()
            assertTrue("never rerouted\n${run.describe(seed)}", first != null)
            assertTrue("rerouted ${(first!!.trueAlongMeters - 400).toInt()} m past the junction\n${run.describe(seed)}",
                first.trueAlongMeters - 400.0 <= 50.0)
            assertEquals("one reroute is enough\n${run.describe(seed)}", 1, run.reroutes.size)
            assertEquals(1, run.spoken.count { it.text == NavAnnouncer().rerouting() })
        }
    }

    /**
     * A motorway exit peels off at 10°, under the 60° heading check, so only
     * distance can catch a rider who rides past it. Measures how far past the
     * gore that takes at 120 km/h.
     */
    @Test
    fun aMissedMotorwayExitIsCaughtWithinFourHundredMetres() {
        val route = SyntheticRoute(enu).startOn("E40").cruise(MOTORWAY_MPS).heading(0.0).straight(1000.0)
            .turn(10.0, "Take exit 12").straight(150.0).bend(30.0).straight(200.0).bend(40.0).straight(300.0)
        val stayed = SyntheticRoute(enu).heading(0.0).straight(2500.0).path()
        for (seed in SEEDS) {
            val run = session(route, SimRider(stayed, MOTORWAY_MPS), GpsErrorModel.OPEN_SKY, seed,
                reroute = { pos, _ -> DriveSimulator.routeAlong(stayed, stayed.nearestS(pos)) })
            val first = run.reroutes.firstOrNull()
            assertTrue("never rerouted\n${run.describe(seed)}", first != null)
            assertTrue("rerouted ${(first!!.trueAlongMeters - 1000).toInt()} m past the exit\n${run.describe(seed)}",
                first.trueAlongMeters - 1000.0 <= 400.0)
        }
    }

    /** Out along a road and back on the same tarmac, then off it (#1084, #1009). */
    private fun outAndBack() = SyntheticRoute(enu).startOn("Dyke Road").heading(90.0).straight(800.0)
        .turn(180.0, "Make a U-turn", sign = 8).straight(600.0)
        .turn(-90.0, "Turn left onto Harbour Lane").straight(250.0)

    @Test
    fun anOutAndBackRouteIsNeverTakenForOffRoute() {
        for (seed in 1L..200L) {
            val run = session(outAndBack(), gps = GpsErrorModel.OPEN_SKY, seed = seed)
            assertEquals("off route on an out-and-back\n${run.describe(seed)}", 0, run.offRouteShown.size)
            assertEquals("never arrived\n${run.describe(seed)}", 1, run.arrivals.size)
        }
    }

    /**
     * #1200: an A→B line with no planned stops that does not end where it
     * starts was placed by the global snap, which on the way out is as near
     * the return leg as the outbound one. Measured over 200 drives before the
     * fix: 26 on [GpsErrorModel.OPEN_SKY] (87 on [GpsErrorModel.URBAN])
     * announced the return leg's next instruction — "In 200 meters, Arrive at
     * destination" — while riding out, 600 m before the U-turn. After it, 0
     * on open sky and 6 in town, where a multipath jump backwards can still
     * be taken as a U-turn onto the return leg (#1084's rule).
     */
    @Test
    fun anOutAndBackRouteNeverAnnouncesTheReturnLegOnTheWayOut() {
        for (seed in 1L..200L) {
            val run = session(outAndBack(), gps = GpsErrorModel.OPEN_SKY, seed = seed)
            // On the way back at most 850 m remain; more than that is the way out.
            val beforeUTurn = run.spoken.filter { it.instruction?.sign == 4 && (it.trueMetersToTurn ?: 0.0) > 850.0 }
            assertTrue("return leg announced outbound\n${run.describe(seed)}", beforeUTurn.isEmpty())
        }
    }

    /**
     * The forward-only snap does not follow a rider back along a plain line
     * (#1200): progress holds at the furthest point. The heading check is what
     * catches a rider who turns round where the route goes on (#1009).
     */
    @Test
    fun aRiderWhoTurnsBackOnAPlainLineIsRerouted() {
        val route = SyntheticRoute(enu).startOn("Main Street").heading(0.0).straight(1200.0)
        val ridden = SyntheticRoute(enu).heading(0.0).straight(500.0).turn(180.0, "x").straight(500.0).path().rounded()
        for (seed in SEEDS) {
            val run = session(route, SimRider(ridden, TOWN_MPS), GpsErrorModel.OPEN_SKY, seed)
            val first = run.reroutes.firstOrNull()
            assertTrue("never rerouted\n${run.describe(seed)}", first != null)
            assertTrue("rerouted ${(first!!.trueAlongMeters - 500).toInt()} m after turning\n${run.describe(seed)}",
                first.trueAlongMeters - 500.0 <= 100.0)
            assertEquals("arrived riding away\n${run.describe(seed)}", 0, run.arrivals.size)
        }
    }

    @Test
    fun aTunnelWithNoFixesDoesNotReroute() {
        val route = SyntheticRoute(enu).startOn("Ring").cruise(FAST_MPS).heading(45.0).straight(3000.0)
        for (seed in SEEDS) {
            val run = session(route, SimRider(route.path().rounded(), FAST_MPS, dropouts = listOf(800.0..1800.0)),
                GpsErrorModel.OPEN_SKY, seed)
            assertEquals("rerouted after the tunnel\n${run.describe(seed)}", 0, run.reroutes.size)
            assertEquals(1, run.arrivals.size)
        }
    }

    /** #1011: parking 100 m short of the destination still ends navigation. */
    @Test
    fun parkingShortOfTheDestinationArrives() {
        val route = SyntheticRoute(enu).heading(0.0).straight(1000.0)
        val parked = SyntheticRoute(enu).heading(0.0).straight(900.0).path()
        val run = session(route, SimRider(parked, TOWN_MPS, dwellAtEndS = 30.0), GpsErrorModel.OPEN_SKY)
        assertEquals(run.transcript(), 1, run.arrivals.size)
        assertEquals(0, run.reroutes.size)
    }

    /** #1010: offline, "Rerouting" is said once and the retries back off. */
    @Test
    fun failedReroutesAreAnnouncedOnceAndBackOff() {
        val ridden = SyntheticRoute(enu).heading(0.0).straight(400.0).turn(-90.0, "x").straight(2000.0).path().rounded()
        val run = session(town(), SimRider(ridden, TOWN_MPS), GpsErrorModel.OPEN_SKY)
        assertEquals(run.transcript(), 1, run.spoken.count { it.text == NavAnnouncer().rerouting() })
        val gaps = run.reroutes.zipWithNext { a, b -> (b.t - a.t) * 1000 }
        assertTrue(run.transcript(), run.reroutes.size >= 3)
        gaps.forEachIndexed { i, gap ->
            val cooldown = NavPolicy.rerouteCooldownMs(i + 1)
            assertTrue("retry ${i + 1} after $gap ms\n${run.transcript()}", gap > cooldown - 1000)
        }
    }

    /**
     * #1283: the line the rider left is no longer theirs to follow. Leaves the
     * town route at its first turn with every reroute failing, and no turn is
     * spoken from "Rerouting" on.
     */
    @Test
    fun noTurnFromTheOldRouteIsSpokenAfterRerouting() {
        val ridden = SyntheticRoute(enu).heading(0.0).straight(400.0).turn(-90.0, "x").straight(600.0).path().rounded()
        for (seed in SEEDS) {
            val run = session(town(), SimRider(ridden, TOWN_MPS), GpsErrorModel.OPEN_SKY, seed)
            val left = run.spoken.indexOfFirst { it.text == NavAnnouncer().rerouting() }
            assertTrue("never rerouted\n${run.describe(seed)}", left >= 0)
            val stale = run.spoken.drop(left).filter { it.instruction != null }
            assertTrue("old route: ${stale.map { it.text }}\n${run.describe(seed)}", stale.isEmpty())
        }
    }

    /** #1283: rides straight on past the first turn, reroutes failing, and
     *  meets the route again at Mill Lane: guidance carries on from there. */
    @Test
    fun aRiderWhoRejoinsTheRouteHearsItsPromptsAgain() {
        val ridden = SyntheticRoute(enu).heading(0.0).straight(650.0).turn(90.0, "x").straight(300.0)
            .turn(-60.0, "x").straight(400.0).path().rounded()
        for (seed in SEEDS) {
            val run = session(town(), SimRider(ridden, TOWN_MPS), GpsErrorModel.OPEN_SKY, seed)
            val left = run.spoken.indexOfFirst { it.text == NavAnnouncer().rerouting() }
            assertTrue("never rerouted\n${run.describe(seed)}", left >= 0)
            assertTrue("silent after rejoining\n${run.describe(seed)}",
                run.spoken.drop(left).any { it.instruction?.sign == 4 })
            assertEquals("never arrived\n${run.describe(seed)}", 1, run.arrivals.size)
        }
    }

    /**
     * #1283: the off-route run belongs to the line that was left. The fresh
     * line opens with a U-turn, so the rider is still pointing away from it
     * when it arrives, and must hear that U-turn rather than silence.
     */
    @Test
    fun aFreshRouteThatOpensWithAUTurnIsSpoken() {
        val ridden = SyntheticRoute(enu).heading(0.0).straight(400.0).turn(-90.0, "x").straight(600.0).path().rounded()
        for (seed in SEEDS) {
            val run = session(town(), SimRider(ridden, TOWN_MPS), GpsErrorModel.OPEN_SKY, seed,
                reroute = { pos, _ -> turnBackFrom(pos) })
            val at = run.reroutes.first().t
            assertTrue("new route not spoken\n${run.describe(seed)}", run.spoken.any {
                it.instruction?.text == "Make a U-turn onto Station Street" && it.t - at <= 2
            })
        }
    }

    /** East from [pos], back the way a rider on course west came. */
    private fun turnBackFrom(pos: LatLon) = SyntheticRoute(Enu(pos)).startOn("Station Street").heading(90.0)
        .straight(200.0).turn(-90.0, "Make a U-turn onto Station Street", sign = -8).straight(300.0).route()

    private companion object {
        const val TOWN_MPS = 13.9
        const val FAST_MPS = 25.0
        const val MOTORWAY_MPS = 33.3
        val SEEDS = 1L..30L
        val GOLDEN_SEEDS = 1L..10L
        const val GOLDEN_MAX_SECONDS = 7_200
    }
}

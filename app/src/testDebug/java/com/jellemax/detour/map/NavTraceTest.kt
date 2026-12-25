package com.jellemax.detour.map

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.map.drivesim.DeviceTrace
import com.jellemax.detour.map.drivesim.GoldenRoute
import com.jellemax.detour.map.drivesim.SimRun
import com.jellemax.detour.ui.MapScreenState
import com.jellemax.detour.ui.SpinResult
import com.jellemax.detour.ui.progressOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debug build's navigation trace, and that the simulator reads it back. */
class NavTraceTest {

    private var clockMs = 5_000L
    private val time = NavTraceTime { clockMs }
    private val lines = mutableListOf<NavTraceLine>()
    private val trace = NavTraceRecorder(time) { lines += it }

    private val golden = GoldenRoute.load("roundabouts-esch-differdange")
    private val route = golden.route
    private val other = route.copy(instructions = route.instructions.map { it.copy(text = OTHER) })

    private fun events() = lines.map { it.full.split('\t')[1] }

    private var fixElapsedMs = 0L

    /** Drive clock that passes between the surface taking its `now` and the trace. */
    private var workMs = 0L

    /** The surface reads a new fix at [pos], or the one it has [again]. */
    private fun fixAt(pos: LatLon, onRoute: RouteResult = route, offRoute: Boolean = false, again: Boolean = false) {
        if (!again) fixElapsedMs++
        val now = clockMs
        clockMs += workMs
        val screen = MapScreenState(SpinResult(golden.destination, route = onRoute, navigating = true), null)
        trace.fix(onRoute, golden.destination, progressOn(screen, onRoute, pos)!!.first, offRoute, fixElapsedMs, now)
    }

    @Test
    fun aSessionOpensWithItsRouteAndWritesABannerOnlyWhenItChanges() {
        fixAt(route.polyline.first())
        fixAt(route.polyline.first())
        assertEquals(listOf("start", "route", "banner"), events())
        assertTrue(lines.first().first)
        assertTrue("a route is too long for logcat", lines[1].summary!!.length < 100)
    }

    @Test
    fun aPromptIsWrittenOnceTheVoiceSaysItAndOtherSpeechIsNot() {
        fixAt(route.polyline.first())
        trace.prompt("Turn left")
        trace.spoken("Speed camera ahead")
        assertTrue("speak" !in events())
        trace.spoken("Turn left")
        trace.spoken("Turn left")
        assertEquals("t=0\tspeak\t\"Turn left\"", lines.last().full)
        assertEquals(1, events().count { it == "speak" })
    }

    @Test
    fun offRouteRerouteAndArrivalAreWrittenAndNothingAfterTheEnd() {
        val at = route.polyline.first()
        fixAt(at)
        fixAt(at, offRoute = true)
        fixAt(at, offRoute = true)
        trace.rerouteRequested()
        val fresh = route.copy(waypoints = listOf(at))
        trace.rerouted(fresh)
        fixAt(at, onRoute = fresh)
        trace.arrived(golden.destination)
        trace.end()
        trace.end()
        trace.rerouted(null)
        assertEquals(
            listOf("start", "route", "banner", "off_route", "reroute_request", "reroute", "route", "on_route",
                "arrive", "end"),
            events(),
        )
    }

    @Test
    fun duringAReplayTimeIsThePlaceInTheRouteWhateverThePacing() {
        fixAt(route.polyline.first())
        time.replayFix(100, 1_000L)
        clockMs += 60_000L // slow pacing: the clock ran past the route's own time
        time.replayFix(101, 1_000L)
        clockMs += 400L
        trace.mark("here")
        assertEquals("t=101\there", lines.last().full)
        time.replayEnded()
        trace.mark("after")
        assertEquals("t=60\tafter", lines.last().full)
    }

    @Test
    fun aReplayedFixIsWrittenOnceWithTheDriveClockAndKeptOutOfLogcat() {
        time.replayFix(7, 1_000L)
        fixAt(route.polyline.first())
        fixAt(route.polyline.first())
        val fixes = lines.filter { "\tfix\t" in it.full }
        assertEquals(listOf("t=7\tfix\t7\t5000"), fixes.map { it.full })
        assertNull(fixes.single().summary)
    }

    /** A reroute hung on this: 15 000 ms by the trace, a few more by the app's
     *  own clock, and the cooldown is over only past 15 000 (#1202). */
    @Test
    fun theDriveClockWrittenIsTheOneTheSurfaceDecidedOn() {
        time.replayFix(7, 1_000L)
        workMs = 5L
        fixAt(route.polyline.first())
        assertEquals("t=7\tfix\t7\t5000", lines.single { "\tfix\t" in it.full }.full)
    }

    /** The replay's fix 8 is out before the surface has it, so the new route is
     *  read on fix 7 first (#1202): no `fix` line until 8 is really read. */
    @Test
    fun aFixReadAgainOnANewRouteIsNotTheReplaysNextOne() {
        val at = route.polyline.first()
        time.replayFix(7, 1_000L)
        fixAt(at)
        time.replayFix(8, 1_000L)
        fixAt(at, onRoute = route.copy(waypoints = listOf(at)), again = true)
        assertEquals("route", events().last())
        fixAt(at)
        assertEquals("t=8\tfix\t8\t5000", lines.last().full)
    }

    @Test
    fun aRerouteWritesTheRouteItGotOrThatItIsTheSame() {
        fixAt(route.polyline.first())
        trace.rerouted(route.copy())
        assertEquals("t=0\treroute\tat=0m\tok=true\tsame", lines.last().full)
        trace.rerouted(other)
        val shown = lines.last()
        assertEquals("t=0\treroute\tat=0m\tok=true", shown.summary)
        assertTrue(OTHER in shown.full)
        trace.rerouted(null)
        assertEquals("t=0\treroute\tat=0m\tok=false", lines.last().full)
    }

    /** Offline and off route, so the second request waits out a 30 s cooldown:
     *  31 fixes at a second each (it must be over 30 s), 27 when the device's clock ran 15% fast. */
    @Test
    fun theSimulatorTimesACooldownOnTheDevicesClock() {
        val start = route.polyline.first()
        val away = List(OFFLINE_FIXES) { LatLon(start.lat + 0.01, start.lon) }
        fun requestGap(clockLines: List<String>): Long {
            val trace = lines.map { it.full } + "t=0\treplay" + clockLines
            val asked = DeviceTrace.parse(trace.joinToString("\n")).simulate(away).transcript().lines()
                .filter { "\treroute_request" in it }.map { it.substringBefore('\t').removePrefix("t=").toLong() }
            return asked[1] - asked[0]
        }
        fixAt(start)
        assertEquals(31L, requestGap(emptyList()))
        assertEquals(27L, requestGap(away.indices.map { "t=$it\tfix\t$it\t${CLOCK_MS + it * 1_150L}" }))
    }

    /** A drive off the route from its first fix (or [at] each second), on
     *  [between]'s answers. There, "route" is the line that shows [other], and [OTHER_ROUTE] its JSON. */
    private fun driveAway(
        vararg between: String,
        held: Boolean = true,
        at: (Int) -> LatLon = { LatLon(route.polyline.first().lat + 0.01, route.polyline.first().lon) },
    ): SimRun {
        fixAt(route.polyline.first())
        val opening = lines.map { it.full }
        fixAt(route.polyline.first(), onRoute = other)
        val otherLine = lines.map { it.full }.last { "\troute\t" in it }
        val hold = if (held) listOf("t=9\tfix\t9\t${CLOCK_MS - 1_000L}") else emptyList()
        val replayed = listOf("t=0\treplay", "t=0\tfix\t0\t$CLOCK_MS") +
            between.map { if (it == "route") otherLine else it.replace(OTHER_ROUTE, otherLine.substringAfterLast('\t')) }
        return DeviceTrace.parse((opening + hold + replayed).joinToString("\n")).simulate(List(AWAY_FIXES, at))
    }

    private fun SimRun.secondOf(event: String): Long =
        transcript().lines().first { event in it }.substringBefore('\t').removePrefix("t=").toLong()

    /** The router may give the same route again. The map doesn't change for it, so
     *  the trace has no `route` line, and the next answer's route isn't this one's. */
    @Test
    fun aSameAnswerIsTheRouteShownBeforeIt() {
        val run = driveAway(
            "t=2\treroute_request", "t=2\treroute\tat=0m\tok=true\tsame", "t=3\tfix\t3\t${CLOCK_MS + 3_000L}",
            "t=20\treroute_request", "t=20\treroute\tat=0m\tok=true\t$OTHER_ROUTE", "route", "t=20\tbanner",
        )
        assertEquals(route.instructions.first().text, run.routes[1].instructions.first().text)
        assertEquals(OTHER, run.routes[2].instructions.first().text)
    }

    /** The app took another route but never came to show it: the simulator shows
     *  it, so its banner is one the device's trace lacks. */
    @Test
    fun anAcceptedRouteThatIsNeverShownIsADifference() {
        val simulated = driveAway(
            "t=2\treroute_request", "t=2\treroute\tat=0m\tok=true\t$OTHER_ROUTE", "t=3\tfix\t3\t${CLOCK_MS + 3_000L}",
        )
        assertEquals(OTHER, simulated.routes[1].instructions.first().text)
        assertTrue(simulated.transcript().lines().any { "\tbanner\t" in it && OTHER in it })
    }

    /** A `fix` right behind the `route`: the map took both in one frame, so the
     *  new route's banner waits for that fix. */
    @Test
    fun aRouteThatCameWithTheNextFixIsNotReadAgainstTheOldOne() {
        val asked = arrayOf("t=2\treroute_request", "t=2\treroute\tat=0m\tok=true\t$OTHER_ROUTE", "route")
        val reread = driveAway(*asked, "t=2\tbanner")
        assertEquals(reread.secondOf("\treroute\t"), reread.secondOf(OTHER))
        trace.end()
        lines.clear()
        val together = driveAway(*asked, "t=3\tfix\t3\t${CLOCK_MS + 3_000L}")
        assertEquals(together.secondOf("\treroute\t") + 1, together.secondOf(OTHER))
    }

    /** The next fix can beat the answer within a second. The app reads it on the
     *  old route, here back on that route, before the answer replaces it. */
    @Test
    fun aFixThatBeatTheAnswerIsReadOnTheOldRoute() {
        val asked = "t=2\treroute_request"
        val fix = "t=3\tfix\t3\t${CLOCK_MS + 3_000L}"
        val answer = "t=3\treroute\tat=0m\tok=true\t$OTHER_ROUTE"
        fun order(vararg between: String): List<String> {
            trace.end()
            lines.clear()
            val start = route.polyline.first()
            val run = driveAway(*between, held = false) { t -> if (t < 3) LatLon(start.lat + 0.01, start.lon) else start }
            return run.transcript().lines().map { it.split('\t')[1] }.filter { it == "on_route" || it == "reroute" }
        }
        assertEquals(listOf("on_route", "reroute"), order(asked, fix, answer, "route", "t=3\tbanner"))
        assertEquals(listOf("reroute", "on_route"), order(asked, answer, "route", fix))
    }

    /** Guidance that began before any replayed fix began where its route does,
     *  so the rider is only off it once the replay moves them. */
    @Test
    fun guidanceStartedAwayFromTheReplayIsOnItsRouteUntilTheFirstFix() {
        assertEquals(-1L, driveAway().secondOf("\toff_route"))
        trace.end()
        lines.clear()
        assertEquals(2L, driveAway(held = false).secondOf("\toff_route"))
    }

    /** The two transcripts must be comparable line by line, so a session with
     *  nothing lost on the way comes out the same from both. */
    @Test
    fun aDeviceThatDeliversEverythingWritesTheSimulatorsTranscript() {
        val points = (0..golden.path.length.toInt() step STEP_M).map {
            val (e, n) = golden.path.pointAt(it.toDouble())
            golden.path.enu.toLatLon(e, n)
        }
        val screen = MapScreenState(SpinResult(golden.destination, route = route, navigating = true), null)
        val announcer = NavAnnouncer()
        for (t in -1..points.lastIndex) {
            if (t >= 0) time.replayFix(t, 1_000L)
            val pos = points[t.coerceAtLeast(0)]
            val progress = progressOn(screen, route, pos)!!.first
            trace.fix(route, golden.destination, progress, offRouteShown = false, fixElapsedMs = t.toLong(), nowMs = clockMs)
            announcer.onProgress(progress, if (t in 0 until points.lastIndex) STEP_M.toDouble() else 0.0)?.let {
                trace.prompt(it)
                trace.spoken(it)
            }
        }
        val device = lines.map { it.full }.filterNot { "\tstart" in it || "\troute\t" in it || "\tfix\t" in it }
        val simulated = DeviceTrace.parse(lines.joinToString("\n") { it.full }).simulate(points).transcript().lines()
            .filterNot { "\tarrive" in it }
        assertTrue("$device", device.size > MIN_EVENTS)
        // Metres along the route on the device, along the drive in the
        // simulator; and what was said standing at the start is before t=0.
        fun comparable(line: String) = line.substringBefore("\tat=").replace("t=-3\t", "t=0\t")
        assertEquals(simulated.map(::comparable), device.map(::comparable))
    }

    private companion object {
        const val STEP_M = 15
        const val OFFLINE_FIXES = 60
        const val AWAY_FIXES = 90
        const val OTHER = "Another way"
        const val OTHER_ROUTE = "<other>"
        const val CLOCK_MS = 1_800_000_000_000L
        const val MIN_EVENTS = 20
    }
}

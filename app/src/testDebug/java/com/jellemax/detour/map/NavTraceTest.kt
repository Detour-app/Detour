package com.jellemax.detour.map

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.map.drivesim.DeviceTrace
import com.jellemax.detour.map.drivesim.GoldenRoute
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

    private fun events() = lines.map { it.full.split('\t')[1] }

    private fun fixAt(pos: LatLon, onRoute: RouteResult = route, offRoute: Boolean = false) {
        val screen = MapScreenState(SpinResult(golden.destination, route = onRoute, navigating = true), null)
        trace.fix(onRoute, golden.destination, progressOn(screen, onRoute, pos)!!.first, offRoute)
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
        trace.rerouted(ok = true)
        fixAt(at, onRoute = route.copy(waypoints = listOf(at)))
        trace.arrived(golden.destination)
        trace.end()
        trace.end()
        trace.rerouted(ok = false)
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
            trace.fix(route, golden.destination, progress, offRouteShown = false)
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
        assertEquals(simulated.map(::comparable), device.map(::comparable).take(simulated.size))
    }

    private companion object {
        const val STEP_M = 15
        const val OFFLINE_FIXES = 60
        const val CLOCK_MS = 1_800_000_000_000L
        const val MIN_EVENTS = 20
    }
}

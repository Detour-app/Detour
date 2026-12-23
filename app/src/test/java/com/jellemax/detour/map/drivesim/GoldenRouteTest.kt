package com.jellemax.detour.map.drivesim

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1 of docs/NAVIGATION_TEST_BENCH.md: every recorded route in
 * testdata/nav/golden/ ridden with no GPS error at the router's own
 * per-instruction speed, through [RoutingClient.parseRoute][com.jellemax.detour.data.RoutingClient.parseRoute],
 * `NavEngine`, `NavPolicy` and `NavAnnouncer` as the phone's per-fix loop calls
 * them ([DriveSimulator]), and the transcript compared with `<case>.expected.txt`.
 *
 * In `app/src/test`, not `shared/src/androidHostTest`, because the loop that
 * decides reroute and arrival (`NavPolicy`) is app-internal, and one copy of
 * that loop is enough.
 *
 * A changed transcript is a review, not a failure to paper over: regenerate
 * with `DETOUR_GOLDEN_UPDATE=1 ./gradlew :app:testDebugUnitTest --tests '*GoldenRouteTest*'`
 * and read the diff.
 */
class GoldenRouteTest {

    @Test
    fun everyRecordedRouteSaysWhatItsTranscriptSays() {
        val update = System.getProperty(UPDATE_PROPERTY).orEmpty().isNotEmpty()
        val changed = mutableListOf<String>()
        for (golden in GoldenRoute.all()) {
            val run = DriveSimulator(golden.trip(), golden.rider(), GpsErrorModel.PERFECT, seed = 1L).run(MAX_SECONDS)
            val actual = run.transcript() + "\n"
            val file = File(GoldenRoute.dir, golden.name + GoldenRoute.EXPECTED)
            if (update) {
                file.writeText(actual)
            } else if (!file.exists() || file.readText() != actual) {
                changed += golden.name
                println("== ${golden.name}: transcript differs from ${file.name}\n$actual")
            }
        }
        assertTrue("transcripts changed: $changed (see the output; DETOUR_GOLDEN_UPDATE=1 rewrites them)",
            changed.isEmpty())
    }

    /** What a rider on a perfect receiver must get on every real route: no
     *  "Off route", no reroute, one arrival near where they asked to go. */
    @Test
    fun aPerfectRiderArrivesOnEveryRecordedRouteWithoutRerouting() {
        for (golden in GoldenRoute.all()) {
            val run = DriveSimulator(golden.trip(), golden.rider(), GpsErrorModel.PERFECT, seed = 1L).run(MAX_SECONDS)
            val why = "${golden.name}\n${run.transcript()}"
            assertEquals("false \"Off route\" on $why", 0, run.offRouteShown.size)
            assertEquals("false reroute on $why", 0, run.reroutes.size)
            assertEquals("never arrived on $why", 1, run.arrivals.size)
        }
    }

    private companion object {
        const val UPDATE_PROPERTY = "detour.navGoldenUpdate"
        const val MAX_SECONDS = 7_200
    }
}

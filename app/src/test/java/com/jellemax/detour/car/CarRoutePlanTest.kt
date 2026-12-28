package com.jellemax.detour.car

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.NetworkFailureException
import com.jellemax.detour.data.NoRouteException
import com.jellemax.detour.data.NoRoutingServerException
import com.jellemax.detour.data.OutsideMapException
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.data.ServerConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Google's Android Auto review: how to start navigation, and what a failure says. */
class CarRoutePlanTest {

    private val here = LatLon(51.2, 3.2)
    private val there = LatLon(51.21, 3.23)

    private fun route(vararg cues: String) = RouteResult(
        polyline = listOf(here, there),
        waypoints = emptyList(),
        distanceMeters = 2_400.0,
        timeMs = 240_000,
        instructions = cues.map {
            NavInstruction(it, distanceMeters = 1_200.0, sign = 0, startIndex = 0, endIndex = 1)
        },
    )

    private fun trip(route: RouteResult = route("Turn left", "Arrive")) =
        CarTrip(here, there, "Kruispoort", route, ServerConfig())

    private fun stateAfter(plan: suspend (LatLon) -> CarTrip): CarRouteState = runBlocking {
        CarRoutePlan(plan = plan).also { it.run(flowOf(here)) }.state.value
    }

    @Test
    fun aRouteWithTurnsIsReadyToStart() {
        val trip = trip()
        assertEquals(CarRouteState.Ready(trip), stateAfter { trip })
    }

    @Test
    fun theRouteStartsWhereTheCarIs() {
        var from: LatLon? = null
        stateAfter { from = it; trip() }
        assertEquals(here, from)
    }

    @Test
    fun aRouteWithoutTurnsCannotBeStarted() {
        assertEquals(CarRouteState.Failed(CarRouteProblem.NO_ROUTE), stateAfter { trip(route()) })
    }

    @Test
    fun everyFailureHasItsOwnReason() {
        val expected = mapOf(
            NoRoutingServerException() to CarRouteProblem.NO_SERVER,
            OutsideMapException("off the map") to CarRouteProblem.OUTSIDE_MAP,
            NoRouteException("no path") to CarRouteProblem.NO_ROUTE,
            NetworkFailureException(timedOut = false, cause = IOException()) to CarRouteProblem.UNREACHABLE,
            NetworkFailureException(timedOut = true, cause = IOException()) to CarRouteProblem.UNREACHABLE,
            IOException("HTTP 500") to CarRouteProblem.OTHER,
        )
        expected.forEach { (error, problem) ->
            assertEquals(CarRouteState.Failed(problem), stateAfter { throw error })
        }
    }

    @Test
    fun aRetryAfterAFailureGetsTheRoute() = runBlocking {
        var calls = 0
        val trip = trip()
        val plan = CarRoutePlan { if (calls++ == 0) throw IOException("HTTP 502") else trip }
        plan.run(flowOf(here))
        assertEquals(CarRouteState.Failed(CarRouteProblem.OTHER), plan.state.value)
        plan.run(flowOf(here))
        assertEquals(CarRouteState.Ready(trip), plan.state.value)
    }

    @Test
    fun noLocationSaysSoAndStillRoutesOnceThereIsOne() = runBlocking {
        val positions = MutableStateFlow<LatLon?>(null)
        val trip = trip()
        val plan = CarRoutePlan(locationWaitMs = 10) { trip }
        val job = launch { plan.run(positions.filterNotNull()) }
        withTimeout(5_000) { plan.state.first { it == CarRouteState.Failed(CarRouteProblem.NO_LOCATION) } }
        positions.value = here
        withTimeout(5_000) { plan.state.first { it == CarRouteState.Ready(trip) } }
        job.join()
    }

    @Test
    fun aSlowServerShowsThatItIsWorking() = runBlocking {
        val plan = CarRoutePlan { awaitCancellation() }
        val job = launch { plan.run(flowOf(here)) }
        withTimeout(5_000) { plan.state.first { it == CarRouteState.Working } }
        job.cancel()
    }

    @Test
    fun aServerThatNeverAnswersEndsAsUnreachable() = runBlocking {
        val plan = CarRoutePlan(answerWaitMs = 10) { awaitCancellation() }
        withTimeout(5_000) { plan.run(flowOf(here)) }
        assertEquals(CarRouteState.Failed(CarRouteProblem.UNREACHABLE), plan.state.value)
    }

    @Test
    fun startStandingStillUsesThePreviewedLine() {
        assertFalse(needsFreshLine(trip(), here, moving = false))
        assertFalse(needsFreshLine(trip(), null, moving = false))
    }

    @Test
    fun startOnTheMoveOrElsewhereAsksForANewLine() {
        assertTrue(needsFreshLine(trip(), here, moving = true))
        assertTrue(needsFreshLine(trip(), there, moving = false))
    }

    @Test
    fun theOverviewZoomsOutForALongerRoute() {
        val short = overviewZoom(here, listOf(here, LatLon(51.21, 3.2)), closest = 16.0)
        val long = overviewZoom(here, listOf(here, LatLon(51.5, 3.2)), closest = 16.0)
        assertTrue("$long < $short", long < short)
        assertTrue("$short", short in 10.0..15.0)
        assertEquals(16.0, overviewZoom(here, listOf(here), closest = 16.0), 0.0)
    }
}

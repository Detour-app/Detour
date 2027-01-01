package com.jellemax.detour.data

import com.jellemax.detour.presentation.spinFailureText
import kotlinx.coroutines.runBlocking
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [RoadRoulette.randomRoadPoint] against a fake road fetch: a road spin with no point to give
 * tells the rider the server is down when no fetch got an answer, and that the area has no
 * roads when one did (#1030). The point it does give lies on a road segment whose midpoint is
 * inside the radius, the inner radius and the wedge.
 *
 * `runBlocking` rather than `runTest`, for the reason [SingleFlightTest] gives.
 */
class RoadRouletteSpinTest {

    private val center = LatLon(51.05, 3.72)

    private fun spin(radiusMeters: Double, fetch: suspend (LatLon, Double) -> List<OverpassWay>) = runBlocking {
        RoadRoulette.randomRoadPoint(
            center, radiusMeters, bearingDeg = null, explored = null, minRadiusMeters = 0.0, fetch,
        )
    }

    @Test
    fun anUnreachableServerOnASmallSpinIsReportedAsTheConnection() {
        val down = IOException("connect failed")
        val e = assertFailsWith<IOException> { spin(1_000.0) { _, _ -> throw down } }
        assertSame(down, e)
        assertFalse(spinFailureText(e).contains(RoadRoulette.NO_ROADS_MESSAGE))
    }

    @Test
    fun anUnreachableServerOnALargeSpinIsReportedAsTheConnection() {
        val down = IOException("connect failed")
        val e = assertFailsWith<IOException> { spin(10_000.0) { _, _ -> throw down } }
        assertSame(down, e)
        assertFalse(e is SpinFailure)
    }

    @Test
    fun aServerThatAnsweredWithNoRoadsStillSaysNoRoads() {
        for (radius in listOf(1_000.0, 10_000.0)) {
            val e = assertFailsWith<SpinFailure> { spin(radius) { _, _ -> emptyList() } }
            assertEquals(RoadRoulette.NO_ROADS_MESSAGE, e.message)
        }
    }

    @Test
    fun aWiderSearchThatGotAnAnswerCountsAsAnswered() {
        // First (600 m) fetch fails, every wider one answers empty: the server is up, the
        // area is empty.
        val e = assertFailsWith<SpinFailure> {
            spin(10_000.0) { _, r -> if (r < 1_000.0) throw IOException("blip") else emptyList() }
        }
        assertEquals(RoadRoulette.NO_ROADS_MESSAGE, e.message)
    }

    @Test
    fun aFailedFirstFetchStillFindsARoadOnTheNext() {
        var calls = 0
        val point = spin(10_000.0) { _, _ ->
            if (calls++ == 0) throw IOException("blip")
            listOf(OverpassWay(listOf(0L, 0L), listOf(center, LatLon(center.lat + 0.0005, center.lon))))
        }
        assertTrue(RoadRoulette.distanceMeters(center, point) < 100.0)
        assertEquals(2, calls)
    }

    /** A north-south road of about 22 m whose midpoint is [northMeters] north of [center]. */
    private fun roadAt(northMeters: Double): OverpassWay {
        val mid = RoadRoulette.offset(center, northMeters, bearingRad = 0.0)
        return OverpassWay(
            listOf(0L, 1L),
            listOf(LatLon(mid.lat - 0.0001, mid.lon), LatLon(mid.lat + 0.0001, mid.lon)),
        )
    }

    /** Spins often enough that a road that should be filtered out would turn up. */
    private fun spinMany(
        ways: List<OverpassWay>,
        bearingDeg: Double? = null,
        minRadiusMeters: Double = 0.0,
    ): List<LatLon> = runBlocking {
        List(100) {
            RoadRoulette.randomRoadPoint(
                center, 1_000.0, bearingDeg, explored = null, minRadiusMeters,
            ) { _, _ -> ways }
        }
    }

    @Test
    fun aSpinWithABearingOnlyPicksRoadsInThatWedge() {
        val points = spinMany(listOf(roadAt(-500.0), roadAt(500.0)), bearingDeg = 0.0)
        assertTrue(points.all { it.lat > center.lat }, "picked the road behind the rider")
    }

    @Test
    fun aSpinOnlyPicksRoadsBetweenTheInnerAndOuterRadius() {
        val points = spinMany(listOf(roadAt(100.0), roadAt(700.0), roadAt(1_500.0)), minRadiusMeters = 400.0)
        assertTrue(points.all { RoadRoulette.distanceMeters(center, it) in 650.0..750.0 })
    }

    @Test
    fun roadsThatAreAllOutsideTheFilterCountAsNoRoads() {
        assertFailsWith<SpinFailure> { spinMany(listOf(roadAt(-500.0)), bearingDeg = 0.0) }
        assertFailsWith<SpinFailure> { spinMany(listOf(roadAt(100.0)), minRadiusMeters = 400.0) }
    }

    @Test
    fun roadsWithoutAnyLengthGiveTheFirstOnesStart() {
        val first = LatLon(center.lat + 0.001, center.lon)
        val second = LatLon(center.lat + 0.002, center.lon)
        val ways = listOf(first, second).map { OverpassWay(listOf(0L, 1L), listOf(it, it)) }
        assertEquals(setOf(first), spinMany(ways).toSet())
    }
}

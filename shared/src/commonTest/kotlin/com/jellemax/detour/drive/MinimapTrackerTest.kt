package com.jellemax.detour.drive

import com.jellemax.detour.data.HighwayClass
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [MinimapTracker]'s contract: when to refetch roads, which heading to hold, and what to draw (#1229). */
class MinimapTrackerTest {

    private val here = LatLon(50.85, 4.35)
    private val nowMs = 1_700_000_000_000L

    private fun at(meters: Double, bearingDeg: Double) = RoadRoulette.offset(here, meters, bearingDeg * PI / 180.0)

    private fun way(cls: HighwayClass) = RoadTypeTracker.ClassifiedWay(cls, listOf(here, at(200.0, 0.0)))

    @Test
    fun theFetchedBoxStillCoversTheWidestMapAheadWhenARefetchFirstFires() {
        val box = RoadRoulette.bboxDegrees(here, MinimapTracker.FETCH_RADIUS_M)
        val state = MinimapTracker.withWays(MinimapTracker.State(), listOf(way(HighwayClass.LOCAL)), here)
        val widest = MinimapTracker.radiusFor(100.0)
        assertEquals(1200, widest)
        for (bearing in listOf(0.0, 90.0, 180.0, 270.0)) {
            // One fix a second at 50 m/s.
            val firedAt = generateSequence(0.0) { it + 50.0 }
                .first { MinimapTracker.needsWays(state, at(it, bearing), nowMs) }
            val p = at(firedAt, bearing)
            val edge = when (bearing) {
                0.0 -> LatLon(box.maxLat, p.lon)
                90.0 -> LatLon(p.lat, box.maxLon)
                180.0 -> LatLon(box.minLat, p.lon)
                else -> LatLon(p.lat, box.minLon)
            }
            val ahead = RoadRoulette.distanceMeters(p, edge)
            assertTrue(firedAt >= 1000.0, "bearing $bearing fired at $firedAt m")
            assertTrue(ahead >= widest, "bearing $bearing: $ahead m left ahead")
        }
    }

    @Test
    fun aFailedFetchKeepsTheRoadsAndBacksOff() {
        val roads = listOf(way(HighwayClass.LOCAL))
        val far = at(1100.0, 0.0)
        val started = MinimapTracker.fetchStarted(MinimapTracker.State(ways = roads, waysCenter = here), nowMs)
        val throttle = RoadTypeTracker.FETCH_THROTTLE_MS
        assertFalse(MinimapTracker.needsWays(started, far, nowMs + throttle))
        assertTrue(MinimapTracker.needsWays(started, far, nowMs + throttle + 1))

        val failed = MinimapTracker.withWays(started, null, far)
        assertEquals(roads, failed.ways)
        assertEquals(here, failed.waysCenter)
        assertFalse(MinimapTracker.needsWays(failed, far, nowMs + throttle + 1))
        assertTrue(MinimapTracker.needsWays(failed, far, nowMs + 2 * throttle + 1))
    }

    @Test
    fun anEmptyFetchIsConfirmedAndDoesNotBackOff() {
        val center = at(1100.0, 0.0)
        val state = MinimapTracker.State(ways = listOf(way(HighwayClass.LOCAL)), waysCenter = here, failures = 3)
        val next = MinimapTracker.withWays(state, emptyList(), center)
        assertEquals(0, next.failures)
        assertEquals(center, next.waysCenter)
        assertEquals(emptyList(), next.ways)
        assertFalse(MinimapTracker.needsWays(next, center, nowMs))
    }

    @Test
    fun headingHoldsBelowWalkingPaceAndWithoutABearing() {
        val moving = MinimapTracker.onFix(MinimapTracker.State(), bearingDeg = 90.0, speedMps = 10.0)
        val slow = MinimapTracker.onFix(moving, bearingDeg = 200.0, speedMps = 1.4)
        val noBearing = MinimapTracker.onFix(moving, bearingDeg = null, speedMps = 10.0)
        val turned = MinimapTracker.onFix(moving, bearingDeg = 200.0, speedMps = 1.5)
        assertEquals(90.0, moving.headingDeg, absoluteTolerance = 1e-9)
        assertEquals(90.0, slow.headingDeg, absoluteTolerance = 1e-9)
        assertEquals(90.0, noBearing.headingDeg, absoluteTolerance = 1e-9)
        assertEquals(200.0, turned.headingDeg, absoluteTolerance = 1e-9)
    }

    @Test
    fun roadClassesMapToLineKindsAndTheRouteComesLast() {
        val state = MinimapTracker.State(
            ways = listOf(way(HighwayClass.MOTORWAY), way(HighwayClass.ARTERIAL), way(HighwayClass.LOCAL)),
        )
        val roads = listOf(MinimapKind.MAJOR, MinimapKind.MAJOR, MinimapKind.MINOR)
        assertEquals(roads, MinimapTracker.lines(state, route = null).map { it.kind })

        val withRoute = MinimapTracker.lines(state, route = listOf(here, at(100.0, 0.0)))
        assertEquals(roads + MinimapKind.ROUTE, withRoute.map { it.kind })

        // Every record here has two points: 2 header bytes and 2 x 4 of coordinates.
        val frame = Minimap.encode(here, 0.0, 300, withRoute)
        assertEquals(MinimapKind.ROUTE.code, frame[frame.size - 10].toInt())
    }

    @Test
    fun theRadiusIsTwentyFiveSecondsOfTravelWithinItsLimits() {
        assertEquals(300, MinimapTracker.radiusFor(0.0))
        assertEquals(500, MinimapTracker.radiusFor(20.0))
        assertEquals(1200, MinimapTracker.radiusFor(60.0))
    }
}

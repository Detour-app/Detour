package com.jellemax.detour.car

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSimulatorTest {

    // Due north, then due east: two ~1.1 km legs.
    private val line = listOf(LatLon(50.0, 4.0), LatLon(50.01, 4.0), LatLon(50.01, 4.0157))
    private val sim = RouteSimulator(line)

    @Test
    fun startsAtTheFirstPointHeadingAlongTheFirstLeg() {
        val p = sim.at(0.0)!!
        assertEquals(line[0], p.at)
        assertEquals(0f, p.bearingDeg, 1f)
        assertFalse(p.ended)
    }

    @Test
    fun walksIntoTheSecondLegAndTurns() {
        val firstLeg = RoadRoulette.distanceMeters(line[0], line[1])
        val p = sim.at(firstLeg + 100.0)!!
        assertEquals(50.01, p.at.lat, 1e-6)
        assertTrue(p.at.lon > 4.0)
        assertEquals(90f, p.bearingDeg, 1f)
    }

    @Test
    fun stopsAtTheEnd() {
        val p = sim.at(sim.lengthMeters + 500.0)!!
        assertEquals(line.last(), p.at)
        assertTrue(p.ended)
    }

    @Test
    fun emptyLineHasNoPose() {
        assertNull(RouteSimulator(emptyList()).at(0.0))
    }

    @Test
    fun paceIsTheRoutesAverageWithinBounds() {
        assertEquals(20.0, RouteSimulator.paceMps(2000.0, 100_000), 1e-9)
        assertEquals(RouteSimulator.MAX_MPS, RouteSimulator.paceMps(10_000.0, 10_000), 1e-9)
        assertEquals(RouteSimulator.DEFAULT_MPS, RouteSimulator.paceMps(null, null), 1e-9)
    }
}

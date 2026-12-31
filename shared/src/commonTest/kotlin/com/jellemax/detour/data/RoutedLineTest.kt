package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [RoutedLine.takeIfFor] decides whether a routed line may be saved next to the
 * stops the rider has now (#1323): only when it was routed through those very
 * points, in that order, for that vehicle.
 */
class RoutedLineTest {

    private val a = RouteStop(LatLon(50.8, 3.2), "Home")
    private val b = RouteStop(LatLon(50.9, 3.3))
    private val c = RouteStop(LatLon(51.0, 3.4), "Coast")

    private fun line() = RoutedLine(
        through = listOf(a.at, b.at, c.at),
        mode = TravelMode.MOTO,
        polyline = listOf(a.at, b.at, c.at),
        distanceMeters = 30_000.0,
        timeMs = 1_800_000L,
    )

    private fun saved() = SavedRoute(
        id = 1,
        name = "Coast run",
        createdMs = 1,
        mode = TravelMode.MOTO,
        stops = listOf(a, b, c),
        polyline = listOf(a.at, c.at),
        distanceMeters = 30_000.0,
        timeMs = 1_800_000L,
    )

    @Test fun theSameStopsAndModeKeepTheLine() {
        assertEquals(line(), line().takeIfFor(listOf(a, b, c), TravelMode.MOTO))
    }

    @Test fun aRenamedStopKeepsTheLine() {
        assertEquals(line(), line().takeIfFor(listOf(a, b.copy(name = "Lunch"), c), TravelMode.MOTO))
    }

    @Test fun aMovedStopDropsTheLine() {
        val moved = b.copy(at = LatLon(50.95, 3.3))
        assertNull(line().takeIfFor(listOf(a, moved, c), TravelMode.MOTO), "old line saved with a moved stop")
    }

    @Test fun anAddedStopDropsTheLine() {
        val added = RouteStop(LatLon(51.1, 3.5))
        assertNull(line().takeIfFor(listOf(a, b, c, added), TravelMode.MOTO), "old line saved with an added stop")
    }

    @Test fun aRemovedStopDropsTheLine() {
        assertNull(line().takeIfFor(listOf(a, c), TravelMode.MOTO), "old line saved with a removed stop")
    }

    @Test fun reorderedStopsDropTheLine() {
        assertNull(line().takeIfFor(listOf(b, a, c), TravelMode.MOTO), "old line saved with reordered stops")
    }

    @Test fun anotherModeDropsTheLine() {
        assertNull(line().takeIfFor(listOf(a, b, c), TravelMode.CAR), "motorcycle line saved on a car route")
    }

    @Test fun aSavedRoutesOwnLineStillMatchesItsUneditedStops() {
        val route = saved()
        val kept = RoutedLine.of(route).takeIfFor(route.stops, route.mode)
        assertEquals(route.polyline, kept?.polyline, "renaming a route offline lost its line")
        assertEquals(route.distanceMeters, kept?.distanceMeters)
        assertEquals(route.timeMs, kept?.timeMs)
    }
}

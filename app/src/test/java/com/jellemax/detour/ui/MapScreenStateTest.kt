package com.jellemax.detour.ui

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.RouteCandidate
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.map.CameraAuthority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the camera a restored spin result starts with (#427): reopening the app
 * on a candidate list used to hand it a following camera, which took the map
 * back to the rider with none of the three pins in view. Also pins how a
 * planned route's stops (#736) are dropped: ridden past, or a new destination.
 */
class MapScreenStateTest {

    private fun candidate(name: String) = RouteCandidate(
        destination = LatLon(51.2, 4.2),
        name = name,
        route = null,
        straightLineMeters = 1.0,
    )

    @Test
    fun seedWithCandidatesStartsParkedLikeTheSpinThatMadeThem() {
        val s = MapScreenState(SpinResult(candidates = listOf(candidate("A"), candidate("B"))), null)

        assertTrue(
            "#427: a restored candidate list must not hand the camera back to the follow loop",
            s.camAuthority.camSuspended,
        )
        assertEquals(CameraAuthority.ParkReason.Spin, s.camAuthority.parkedBy)
        // Same park the spin took: no quiet-window stamp, following intent kept.
        assertEquals(0L, s.camAuthority.lastGestureMs)
        assertTrue(s.camAuthority.followMe)
    }

    @Test
    fun seedWithoutCandidatesStartsFollowing() {
        val s = MapScreenState(SpinResult(destination = LatLon(51.2, 4.2), destinationName = "A"), null)

        assertFalse(s.camAuthority.camSuspended)
        assertTrue(s.camAuthority.following)
    }

    /** #1022: a failed spin's message showed up in the Navigate panel of the
     *  place picked after it. */
    @Test
    fun aNewDestinationDropsAnEarlierError() {
        val s = MapScreenState(SpinResult(), null)
        s.error = "Not enough roads for a round trip"

        s.destination = LatLon(52.0, 5.1)
        assertNull(s.error)

        s.error = "Navigation failed"
        s.destination = LatLon(52.0, 5.1)
        assertEquals("re-picking the same place keeps its own error", "Navigation failed", s.error)

        s.destination = null
        assertNull("the dock's clear drops it too", s.error)
    }

    @Test
    fun aNewDestinationKeepsADeniedLocation() {
        val s = MapScreenState(SpinResult(), null)
        s.error = LOCATION_DENIED_ERROR

        s.destination = LatLon(52.0, 5.1)
        assertEquals(LOCATION_DENIED_ERROR, s.error)
    }

    private val store = LatLon(52.0, 5.1)
    private val bakery = LatLon(52.0, 5.2)
    private val work = LatLon(52.0, 5.3)

    @Test
    fun aStopRiddenPastIsPassedAndTheRestStayAhead() {
        val s = MapScreenState(SpinResult(destination = work, vias = listOf(store, bakery)), null)
        val line = (0..60).map { LatLon(52.0, 5.0 + it * 0.005) }

        s.followRoute(line, LatLon(52.0, 5.0))
        assertEquals(listOf(store, bakery), s.vias)
        s.followRoute(line, LatLon(52.0, 5.15))
        assertEquals(listOf(bakery), s.vias)
    }

    /** #736: the way back of a line through stops is where the global snap
     *  goes wrong, so the forward ride outlives the last stop on its line. */
    @Test
    fun theLineThroughTheStopsIsFollowedPastTheLastOne() {
        val s = MapScreenState(SpinResult(destination = work, vias = listOf(store)), null)
        val line = (0..60).map { LatLon(52.0, 5.0 + it * 0.005) }

        (0..30).forEach { s.followRoute(line, LatLon(52.0, 5.0 + it * 0.005)) }
        assertTrue(s.vias.isEmpty())
        assertTrue(s.followRoute(line, LatLon(52.0, 5.155)).meters > 0.0)
        assertEquals("a fresh line starts over from its first point", 0.0,
            s.followRoute(line.toList(), LatLon(52.0, 5.0)).meters, 1.0)
    }

    private fun routeOn(line: List<LatLon>) =
        RouteResult(polyline = line, waypoints = emptyList(), distanceMeters = 0.0, timeMs = 0L)

    /** The screen rebuilt from what it published, as a rotation or a return to
     *  the map rebuilds it — through [SpinResultHolder], so its invariants hold. */
    private fun rebuilt(s: MapScreenState): MapScreenState {
        SpinResultHolder.publish(
            SpinResult(s.destination, s.destinationName, s.route, s.candidates, s.navigating, s.vias, s.viaRide)
        )
        SpinResultHolder.keepRide(s.viaRide)
        return MapScreenState(SpinResultHolder.state.value, null).also { SpinResultHolder.publish(SpinResult()) }
    }

    /** #736: home → store → home on one road. Rebuilt on the way back, the
     *  ride must carry on from where the rider was, not from metre zero —
     *  where the global snap would put a rider near home at the start again. */
    @Test
    fun aRebuiltScreenCarriesOnTheRideOnTheWayBack() {
        val out = (0..20).map { LatLon(52.0, 5.0 + it * 0.005) }
        val line = out + out.reversed().drop(1)
        val s = MapScreenState(SpinResult(destination = out.first(), vias = listOf(out.last())), null)
        s.route = routeOn(line)

        (0..34).forEach { s.followRoute(line, line[it]) }
        assertTrue(s.vias.isEmpty())
        val before = s.followRoute(line, line[34]).meters

        val r = rebuilt(s)
        assertEquals(before, r.viaRide!!.along.meters, 1.0)
        val after = r.followRoute(line, line[36])
        assertTrue("the ride went on from the way back, not from home", after.meters > before)
    }

    /** #736: rebuilt with a stop still ahead, the stops already passed stay
     *  passed and the next one is not re-projected onto the way out. */
    @Test
    fun aRebuiltScreenKeepsTheStopsItProjected() {
        val out = (0..20).map { LatLon(52.0, 5.0 + it * 0.005) }
        val line = out + out.reversed().drop(1)
        val corner = out[10]
        val s = MapScreenState(SpinResult(destination = out.first(), vias = listOf(out.last(), corner)), null)
        s.route = routeOn(line)

        (0..22).forEach { s.followRoute(line, line[it]) }
        assertEquals(listOf(corner), s.vias)

        val r = rebuilt(s)
        r.followRoute(line, line[23])
        assertEquals("the corner on the way back is still ahead", listOf(corner), r.vias)
    }

    @Test
    fun aRideNotOnThePublishedRouteIsNotKept() {
        val line = (0..60).map { LatLon(52.0, 5.0 + it * 0.005) }
        val s = MapScreenState(SpinResult(destination = work, vias = listOf(store)), null)
        s.route = routeOn(line)
        s.followRoute(line, line[1])
        s.route = routeOn(line.map { LatLon(52.001, it.lon) })

        assertNull(rebuilt(s).viaRide)
    }

    @Test
    fun anotherDestinationDropsThePlannedStops() {
        val s = MapScreenState(SpinResult(destination = work, vias = listOf(store, bakery)), null)

        s.destination = work
        assertEquals("rewriting the same destination keeps its stops", listOf(store, bakery), s.vias)
        s.destination = LatLon(51.0, 4.0)
        assertTrue("#736: a new pick must not route through the old route's stops", s.vias.isEmpty())
    }

    @Test
    fun clearingTheDestinationDropsThePlannedStops() {
        val s = MapScreenState(SpinResult(destination = work, vias = listOf(store)), null)

        s.destination = null
        assertTrue(s.vias.isEmpty())
    }

    private fun loop() = RouteResult(
        polyline = listOf(work, store, work),
        waypoints = emptyList(),
        distanceMeters = 30_000.0,
        timeMs = 1_800_000L,
    )

    @Test
    fun aSeededTurnaroundStaysWithTheLoopItShaped() {
        val route = loop()
        val s = MapScreenState(SpinResult(route = route, turnaround = store), null)

        assertEquals(store, s.turnaround)
        s.route = route
        assertEquals("the same loop written back keeps its pin", store, s.turnaround)
    }

    @Test
    fun anyOtherRouteDropsTheTurnaroundPin() {
        val s = MapScreenState(SpinResult(route = loop(), turnaround = store), null)
        s.route = loop()
        assertNull("#889: a new spin or pick must not keep the last loop's pin", s.turnaround)

        val again = MapScreenState(SpinResult(route = loop(), turnaround = store), null)
        again.route = null
        assertNull("#889: the ✕, a mode switch or the end of navigation clears it", again.turnaround)
    }

    /** #921: Go on a loop that ends where it starts, with no stops, guided at
     *  "0 m, arrive" off the global snap's pick of the way back. A closed line
     *  is placed forward only from its first point instead. */
    @Test
    fun aClosedLineWithoutStopsIsFollowedFromItsStart() {
        val s = MapScreenState(SpinResult(), null)
        val out = (0..30).map { LatLon(52.0, 5.0 + it * 0.005) }
        val line = out + out.reversed().drop(1)

        val first = s.followRoute(line, LatLon(52.0, 5.0))
        assertEquals(0.0, first.meters, 1.0)
        val mid = s.followRoute(line, LatLon(52.0, 5.05))
        assertTrue("still on the way out", mid.meters < first.lineMeters / 2)
    }

    /** A plain line, no stops, open at the end, in 30 steps of ~340 m. */
    private val road = (0..30).map { LatLon(52.0, 5.0 + it * 0.005) }

    /** #1200: an A→B line out along a road and part of the way back, which
     *  does not end where it starts, has no stops and so was left to the
     *  global snap, which put a rider on the way out on the way back. */
    @Test
    fun anOpenOutAndBackLineIsPlacedOnTheWayOut() {
        val s = MapScreenState(SpinResult(), null)
        // The way back 4 m north of the way out, and the fixes 3 m north: GPS
        // scatter that leaves every fix nearer the way back.
        val line = road + road.reversed().drop(1).take(15).map { LatLon(52.00004, it.lon) }
        val outMeters = NavEngine.lengthMeters(road)

        (0..20).forEach { s.followRoute(line, LatLon(52.00003, road[it].lon)) }
        val at = s.followRoute(line, LatLon(52.00003, road[20].lon)).meters
        assertTrue("$at m: on the way out, not the way back", at < outMeters)
    }

    /** Joining a line part-way: the first fix is not near its first point,
     *  and the rider is placed where they are, not held at metre zero. */
    @Test
    fun aRiderJoiningALinePartWayIsPlacedWhereTheyAre() {
        val s = MapScreenState(SpinResult(), null)
        val joined = s.followRoute(road, road[20])
        assertEquals(joined.lineMeters * 20 / 30, joined.meters, 5.0)
    }

    /** Off the line by more than the off-route bound, the rider has made no
     *  progress along it; back on it further on, they are picked up there. */
    @Test
    fun aRiderOffTheLineIsHeldThenPickedUpFurtherOn() {
        val s = MapScreenState(SpinResult(), null)
        (0..10).forEach { s.followRoute(road, road[it]) }
        val before = s.followRoute(road, road[10]).meters

        val off = s.followRoute(road, LatLon(52.003, road[14].lon))
        assertEquals("300 m off the line is no progress", before, off.meters, 1.0)
        val back = s.followRoute(road, road[18])
        assertEquals(before * 18 / 10, back.meters, 5.0)
    }

    /** A reroute is a new line from the rider: the ride on the old one is
     *  not carried over, and the new one starts at its own first point. */
    @Test
    fun aRerouteStartsTheNewLineFromItsFirstPoint() {
        val s = MapScreenState(SpinResult(), null)
        (0..20).forEach { s.followRoute(road, road[it]) }
        assertTrue(s.followRoute(road, road[20]).meters > 0.0)

        val fresh = road.subList(20, road.size).map { LatLon(it.lat, it.lon) }
        val on = s.followRoute(fresh, road[20])
        assertEquals(0.0, on.meters, 1.0)
        assertTrue("the ride is on the new line", s.viaRide!!.line === fresh)
    }
}

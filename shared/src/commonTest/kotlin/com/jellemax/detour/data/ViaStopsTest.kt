package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ViaStops]: which stops a planned route is ridden through in-app (#736),
 * and which of them are still ahead as the rider passes them — by progress
 * along the line past each stop's projection, per the owner's decision.
 */
class ViaStopsTest {

    private val home = LatLon(52.0, 5.0)
    private val store = LatLon(52.0, 5.1)
    private val bakery = LatLon(52.0, 5.2)
    private val work = LatLon(52.0, 5.3)

    private fun planned(vararg stops: LatLon): SavedRoute = SavedRoute(
        id = 1L,
        name = "Errands",
        createdMs = 0L,
        mode = TravelMode.MOTO,
        stops = stops.map { RouteStop(it) },
        polyline = emptyList(),
        distanceMeters = null,
        timeMs = null,
    )

    /** A road due east along 52°N, a point every 0.005° (~340 m). */
    private fun road(fromLon: Double, toLon: Double): List<LatLon> {
        val steps = kotlin.math.round(kotlin.math.abs(toLon - fromLon) / 0.005).toInt()
        return (0..steps).map { LatLon(52.0, fromLon + (toLon - fromLon) * it / steps) }
    }

    /** Rides [line], fetched through [vias], fix by fix from a fresh start,
     *  as the map does. */
    private fun rideTo(line: List<LatLon>, vias: List<LatLon>, vararg fixes: LatLon): ViaStops.Ride =
        fixes.fold(null as ViaStops.Ride?) { ride, fix -> ViaStops.follow(ride, line, vias, fix, OFF_M) }!!

    @Test fun theMiddleStopsAreTheVias() {
        assertEquals(listOf(store, bakery), ViaStops.of(planned(home, store, bakery, work)))
    }

    @Test fun aTwoStopRouteHasNoVias() {
        assertEquals(emptyList(), ViaStops.of(planned(home, work)))
    }

    @Test fun theLineStartsAtTheRiderNotAtTheRoutesFirstStop() {
        val rider = LatLon(51.9, 4.9)
        assertEquals(
            listOf(rider, store, work),
            ViaStops.points(rider, ViaStops.of(planned(home, store, work)), work),
            "Go must route from where the rider is, through the store, to work",
        )
    }

    /** The owner's case: a stop off the road is never within any radius of
     *  the rider, but riding past where it projects onto the line passes it. */
    @Test fun anOffRoadStopIsPassedOnceTheRiderIsPastItsProjection() {
        val line = road(5.0, 5.3)
        val farm = LatLon(52.003, 5.1) // ~330 m north of the road
        val fixes = (0..40).map { LatLon(52.0, 5.0 + it * 0.0025) } // up to 5.1

        val before = rideTo(line, listOf(farm, work), *fixes.take(40).toTypedArray()) // up to 5.0975
        assertEquals(listOf(farm, work), ViaStops.ahead(before))

        val past = ViaStops.follow(before, line, listOf(farm, work), LatLon(52.0, 5.102), OFF_M)
        assertEquals(listOf(work), ViaStops.ahead(past))
        assertTrue(RoadRoulette.distanceMeters(LatLon(52.0, 5.102), farm) > 300.0)
    }

    /** Home → store → home on the same road ends where it starts. The first
     *  fix is as near the line's end as its start; it must not pass the store. */
    @Test fun aRoundTripsFirstFixDoesNotPassItsStop() {
        val line = road(5.0, 5.1) + road(5.1, 5.0).drop(1)

        assertEquals(listOf(store), ViaStops.ahead(rideTo(line, listOf(store), home)))
    }

    @Test fun aRoundTripsStopIsPassedOnTheWayBack() {
        val line = road(5.0, 5.1) + road(5.1, 5.0).drop(1)
        val out = (0..40).map { LatLon(52.0, 5.0 + it * 0.0025) }
        val back = (1..10).map { LatLon(52.0, 5.1 - it * 0.0025) }

        val ride = rideTo(line, listOf(store), *(out + back).toTypedArray())
        assertEquals(emptyList(), ViaStops.ahead(ride))
    }

    @Test fun aStopNotYetPassedStaysAheadHoweverFarTheRiderStrays() {
        val line = road(5.0, 5.3)
        val lost = LatLon(52.5, 6.0)
        assertEquals(
            listOf(store, bakery),
            ViaStops.ahead(rideTo(line, listOf(store, bakery), home, lost)),
            "a reroute off the line must still go through every stop not passed",
        )
    }

    /** A gap in fixes (a tunnel, the app in the background) lands the rider
     *  past the window; the rest of the line is searched, so the stops they
     *  rode past while unseen are passed. */
    @Test fun aGapInFixesPassesTheStopsRiddenPastUnseen() {
        val line = road(5.0, 5.3)
        val vias = listOf(store, bakery, work)
        assertEquals(listOf(work), ViaStops.ahead(rideTo(line, vias, home, LatLon(52.0, 5.25))))
    }

    /** A stop on a road the line rides twice lands on the leg after the stop
     *  before it, not on the first leg it happens to be near. */
    @Test fun aLaterStopOnARoadRiddenTwiceProjectsOntoTheLaterLeg() {
        val line = road(5.0, 5.1) + road(5.1, 5.0).drop(1)
        val corner = LatLon(52.0, 5.05)

        val (tip, back) = ViaStops.projectedMeters(line, listOf(store, corner))
        assertTrue(back > tip, "the corner after the store is on the way back: $tip, $back")
    }

    @Test fun aNewLineStartsOverFromItsFirstPoint() {
        val old = road(5.0, 5.3)
        val rerouted = road(5.2, 5.3)
        val farOnOld = rideTo(old, listOf(store, work), home, LatLon(52.0, 5.25))

        val ride = ViaStops.follow(farOnOld, rerouted, listOf(work), LatLon(52.0, 5.2), OFF_M)
        assertEquals(0.0, ride.along.meters, 1.0)
        assertEquals(listOf(work), ride.vias, "a new line is ridden through the stops it was fetched through")
    }

    /** Out to the store, back past the corner, home. Once the store is passed
     *  the corner is the only stop left; it must still be the one on the way
     *  back, not the outbound corner the rider is already past. */
    @Test fun aStopLeftAfterOneIsPassedKeepsItsProjectionOnTheLaterLeg() {
        val line = road(5.0, 5.1) + road(5.1, 5.0).drop(1)
        val corner = LatLon(52.0, 5.05)
        val vias = listOf(store, corner)
        val out = (0..40).map { LatLon(52.0, 5.0 + it * 0.0025) } // to the store
        val back = (1..16).map { LatLon(52.0, 5.1 - it * 0.0025) } // down to 5.06

        var ride = rideTo(line, vias, *(out + back.first()).toTypedArray())
        assertEquals(listOf(corner), ViaStops.ahead(ride))
        // The map hands over what is left; on the same line the ride keeps its own list.
        ride = back.drop(1).fold(ride) { r, fix -> ViaStops.follow(r, line, listOf(corner), fix, OFF_M) }
        assertEquals(listOf(corner), ViaStops.ahead(ride), "at 5.06 on the way back the corner is still ahead")

        ride = (17..24).map { LatLon(52.0, 5.1 - it * 0.0025) } // down to 5.04
            .fold(ride) { r, fix -> ViaStops.follow(r, line, listOf(corner), fix, OFF_M) }
        assertEquals(emptyList(), ViaStops.ahead(ride))
    }

    /** Home → store → home: on the way back the global snap ties to the
     *  outbound leg, which never gets near the end. Placed by the forward
     *  ride, the remaining distance falls to the door and the trip arrives. */
    @Test fun aRoundTripsRemainingDistanceFallsOnTheWayBack() {
        val line = road(5.0, 5.1) + road(5.1, 5.0).drop(1)
        val route = RouteResult(polyline = line, waypoints = emptyList(), distanceMeters = null)
        val out = (0..40).map { LatLon(52.0, 5.0 + it * 0.0025) }
        val back = (1..40).map { LatLon(52.0, 5.1 - it * 0.0025) } // to the door
        val ride = rideTo(line, listOf(store), *(out + back).toTypedArray())

        val forward = NavEngine.progressAlong(route, ride.along, offRouteMeters = 0.0)!!
        assertTrue(forward.remainingMeters < 40.0, "remaining ${forward.remainingMeters} m at the door")
        val global = NavEngine.progress(route, home)!!
        assertTrue(global.remainingMeters > 6000.0, "the global snap's answer, the bug: ${global.remainingMeters}")
    }

    /** #1014, Android Auto's case: no planned stops and a line that does not
     *  close — out east, back west on the other carriageway 11 m north, then
     *  off north — yet the forward ride still places the rider on the way
     *  back, where the global snap takes fixes drifting south for the
     *  outbound leg. */
    @Test fun aLineRidingARoadTwiceWithNoStopsIsFollowedForward() {
        val north = (1..10).map { LatLon(52.0 + it * 0.003, 5.02) }
        val backLeg = road(5.1, 5.02).drop(1).map { LatLon(52.0001, it.lon) }
        val line = road(5.0, 5.1) + backLeg + north
        val route = RouteResult(polyline = line, waypoints = emptyList(), distanceMeters = null)
        assertFalse(ViaStops.closes(line))
        val out = (0..40).map { LatLon(52.0, 5.0 + it * 0.0025) }
        val back = (1..30).map { LatLon(52.0, 5.1 - it * 0.0025) } // 5.025, before the turn north
        val ride = rideTo(line, emptyList(), *(out + back).toTypedArray())

        val forward = NavEngine.progressAlong(route, ride.along, offRouteMeters = 0.0)!!
        val global = NavEngine.progress(route, back.last())!!
        assertTrue(forward.remainingMeters < 4000.0, "remaining ${forward.remainingMeters} m on the way back")
        assertTrue(global.remainingMeters > 9000.0, "the global snap's answer, the bug: ${global.remainingMeters}")
    }

    /** #1084: a route out along a residential road to a turnaround and back
     *  on the same road, then off elsewhere, as the router hands it over: the
     *  return leg is the outbound vertices reversed, so every fix on the way
     *  out is exactly as near the return leg. With ~20 m vertices the forward
     *  window reaches past the turnaround, and floating point used to pick
     *  the return leg ~150 m before it. Fixes every 4 m, as a 1 Hz car fix at
     *  15 km/h would come. */
    @Test fun anOutAndBackOnOneRoadIsNotPlacedOnTheReturnLegEarly() {
        val outbound = (0..34).map {
            LatLon(
                50.8791234 + it * 0.000163 + 0.00002 * kotlin.math.sin(it * 1.7),
                4.6012345 + it * 0.0000917 + 0.00003 * kotlin.math.cos(it * 2.3),
            )
        }
        val elsewhere = (1..20).map { LatLon(outbound[0].lat - it * 0.0009, outbound[0].lon + it * 0.0003) }
        val line = outbound + outbound.reversed().drop(1) + elsewhere
        val turnaround = NavEngine.lengthMeters(outbound)
        var ride: ViaStops.Ride? = null
        for (i in 0 until outbound.size - 1) {
            for (step in 0 until 5) {
                val t = step / 5.0
                val fix = LatLon(
                    outbound[i].lat + (outbound[i + 1].lat - outbound[i].lat) * t,
                    outbound[i].lon + (outbound[i + 1].lon - outbound[i].lon) * t,
                )
                ride = ViaStops.follow(ride, line, emptyList(), fix, OFF_M)
                assertTrue(
                    ride.along.meters <= turnaround + 0.5,
                    "on the way out at vertex $i, placed ${ride.along.meters - turnaround} m past the turnaround",
                )
            }
        }
        // And once round the turnaround, the way back is still followed.
        ride = ViaStops.follow(ride, line, emptyList(), outbound[30], OFF_M)
        ride = ViaStops.follow(ride, line, emptyList(), outbound[25], OFF_M)
        assertTrue(ride.along.meters > turnaround + 100.0, "on the way back: ${ride.along.meters} m")
    }

    /** #1084: turned 100 m short of an out-and-back's turnaround and ridden
     *  back in 4 m fixes. The snap holds through the first few metres back,
     *  then follows the return leg, well inside the 60 m off-route escape. */
    @Test fun anEarlyUTurnOnAnOutAndBackReachesTheReturnLeg() {
        val step = 20.0 / 111_320.0
        val outbound = (0..20).map { LatLon(50.0 + it * step, 3.0) }
        val line = outbound + outbound.reversed().drop(1)
        val turnaround = NavEngine.lengthMeters(outbound)
        val turnedAt = turnaround - 100.0
        var ride: ViaStops.Ride? = null
        for (m in 0..turnedAt.toInt() step 4) ride = ViaStops.follow(ride, line, emptyList(), LatLon(50.0 + m / 111_320.0, 3.0), OFF_M)
        for (back in 4..40 step 4) {
            ride = ViaStops.follow(ride, line, emptyList(), LatLon(50.0 + (turnedAt - back) / 111_320.0, 3.0), OFF_M)
            assertTrue(ride.along.offRouteMeters < 25.0, "$back m back: ${ride.along.offRouteMeters} m off")
        }
        assertEquals(turnaround + 140.0, ride!!.along.meters, absoluteTolerance = 4.5)
    }

    /** #921: an out-and-back from the rider ends where it starts, and so does
     *  a round loop; a line to somewhere else does not. */
    @Test
    fun aLineClosesWhenItEndsWhereItStarts() {
        assertTrue(ViaStops.closes(road(5.0, 5.3) + road(5.3, 5.0)))
        assertTrue(ViaStops.closes(road(5.0, 5.3) + LatLon(52.0005, 5.0)))
        assertFalse(ViaStops.closes(road(5.0, 5.3)))
        assertFalse(ViaStops.closes(listOf(home)))
    }

    private companion object {
        const val OFF_M = 60.0
    }
}

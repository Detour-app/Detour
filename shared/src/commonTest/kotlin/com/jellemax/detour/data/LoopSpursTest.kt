package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [LoopSpurs] through [RoutingClient.parseRoute] (#1219): the out-and-back
 * spur `round_trip` leaves at its own via is cut, and everything that indexes
 * the polyline moves with it.
 *
 * The shape is the one GraphHopper answers with: north along a road to a
 * junction J (index 2), east down a side road to the via (index 4), "Make a
 * U-turn", back up the same points to J (index 6), then on. 0.001° of latitude
 * is ~111 m.
 */
class LoopSpursTest {

    private fun route(exit: String, exitSign: Int, exitText: String) = """
        {"paths":[{
          "distance":734.0,"time":90000,
          "points":{"type":"LineString","coordinates":[
            [5.0,51.0],[5.0,51.001],[5.0,51.002],
            [5.0015,51.002],[5.003,51.002],[5.0015,51.002],
            [5.0,51.002],$exit
          ]},
          "instructions":[
            {"text":"Continue","distance":222,"sign":0,"interval":[0,2],"time":20000},
            {"text":"Turn right onto Spur Lane","distance":145,"sign":2,"interval":[2,4],"time":15000},
            {"text":"Waypoint 1","distance":0,"sign":5,"interval":[4,4],"time":0},
            {"text":"Make a U-turn onto Spur Lane","distance":145,"sign":-98,"interval":[4,6],"time":15000},
            {"text":"$exitText","distance":222,"sign":$exitSign,"interval":[6,8],"time":40000},
            {"text":"Arrive at destination","distance":0,"sign":4,"interval":[8,8],"time":0}
          ],
          "details":{"max_speed":[[0,2,50],[2,6,30],[6,8,70]]}
        }]}
    """.trimIndent()

    /** Leaves J northwards: after the cut, the rider just carries on. */
    private val straightOn = route("[5.0,51.003],[5.0,51.004]", 2, "Turn right onto Main Street")

    /** Leaves J westwards: after the cut, a left turn at J. */
    private val leftAtJ = route("[4.9985,51.002],[4.997,51.002]", 0, "Continue onto West Road")

    @Test
    fun theSpurIsCutAndTheRouteRidesThroughTheJunction() {
        val r = RoutingClient.parseRoute(straightOn, trimViaSpurs = true)
        assertEquals(
            listOf(LatLon(51.0, 5.0), LatLon(51.001, 5.0), LatLon(51.002, 5.0), LatLon(51.003, 5.0), LatLon(51.004, 5.0)),
            r.polyline,
        )
        assertEquals(listOf(0, 0, 4), r.instructions.map { it.sign })
        assertEquals("Continue onto Main Street", r.instructions[1].text)
        assertEquals(listOf(0 to 2, 2 to 4, 4 to 4), r.instructions.map { it.startIndex to it.endIndex })
    }

    @Test
    fun distanceTimeAndSpeedLimitsLoseTheSpur() {
        val r = RoutingClient.parseRoute(straightOn, trimViaSpurs = true)
        assertEquals(734.0 - 290.0, r.distanceMeters!!, 0.01)
        assertEquals(90_000L - 30_000L, r.timeMs)
        assertEquals(
            listOf(SpeedLimitSegment(0, 2, 50.0), SpeedLimitSegment(2, 4, 70.0)),
            r.speedLimits,
        )
        assertTrue(r.waypoints.all { it.lon <= 5.0 }, "no Google via down the cut spur: ${r.waypoints}")
    }

    @Test
    fun theTurnAtTheJunctionIsReadFromTheRoadNowRidden() {
        // GraphHopper said "Continue" coming back west out of the spur; from
        // the north-bound approach the same exit is a left.
        val r = RoutingClient.parseRoute(leftAtJ, trimViaSpurs = true)
        assertEquals(-2, r.instructions[1].sign)
        assertEquals("Turn left onto West Road", r.instructions[1].text)
    }

    @Test
    fun aRouteWithChosenViasIsLeftAlone() {
        // routeVia: a via the rider placed is somewhere they mean to go.
        val r = RoutingClient.parseRoute(straightOn)
        assertEquals(9, r.polyline.size)
        assertTrue(r.instructions.any { LoopSpurs.isUTurn(it.sign) })
        assertEquals(734.0, r.distanceMeters!!, 0.01)
    }

    @Test
    fun aSpurFromTheStartIsNotCutLooseFromTheRider() {
        // The issue's 1 km car repro: the whole loop is one out-and-back, so
        // there is no junction to rejoin at; the loop stays as it came.
        val json = """
            {"paths":[{"distance":323.0,"time":30000,
              "points":{"type":"LineString","coordinates":[
                [6.04985,49.747909],[6.051762,49.748205],[6.052042,49.74823],
                [6.051762,49.748205],[6.04985,49.747909]]},
              "instructions":[
                {"text":"Continue onto N 8","distance":162,"sign":0,"interval":[0,2],"time":15000},
                {"text":"Waypoint 1","distance":0,"sign":5,"interval":[2,2],"time":0},
                {"text":"Make a U-turn onto N 8","distance":162,"sign":-98,"interval":[2,4],"time":15000},
                {"text":"Arrive at destination","distance":0,"sign":4,"interval":[4,4],"time":0}]
            }]}
        """.trimIndent()
        val r = RoutingClient.parseRoute(json, trimViaSpurs = true)
        assertEquals(5, r.polyline.size)
        assertEquals(listOf(0, 5, -98, 4), r.instructions.map { it.sign })
    }

    @Test
    fun aUTurnThatComesBackAnotherWayIsNotCut() {
        // Back down a parallel carriageway: no mirrored points, so cutting
        // would leave a gap in the line.
        val json = straightOn.replace("[5.003,51.002],[5.0015,51.002]", "[5.003,51.002],[5.0015,51.0021]")
        val r = RoutingClient.parseRoute(json, trimViaSpurs = true)
        assertEquals(9, r.polyline.size)
        assertTrue(r.instructions.any { LoopSpurs.isUTurn(it.sign) })
    }

    @Test
    fun signsFollowGraphHoppersAngleBands() {
        assertEquals(listOf(0, 1, -2, 3), listOf(5.0, 30.0, -90.0, 150.0).map(LoopSpurs::signFor))
        assertFalse(LoopSpurs.isUTurn(3))
    }
}

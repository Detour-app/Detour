package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The port swapped org.json for kotlinx.serialization across every wire format
 * the app reads. These pin the behaviours that swap could plausibly have
 * changed — absent vs null vs wrong-type, and the positional arrays whose
 * shapes are other people's (GraphHopper, Overpass, the trace store).
 *
 * Deliberately no network: everything here is a parser fed a literal.
 */
class JsonAccessorTest {

    @Test
    fun missingKeysReturnDefaultsRatherThanThrowing() {
        val o = jsonObjectOf("""{"a": "x"}""")
        assertEquals("", o.optString("missing"))
        assertEquals("fallback", o.optString("missing", "fallback"))
        assertEquals(0, o.optInt("missing"))
        assertEquals(7L, o.optLong("missing", 7L))
        assertTrue(o.optDouble("missing").isNaN())
        assertNull(o.optObject("missing"))
        assertNull(o.optArray("missing"))
    }

    @Test
    fun jsonNullReadsAsAbsent() {
        // The sync server omits fields it has no value for, but GraphHopper
        // sends explicit nulls in speed-limit tuples. Both have to read the
        // same way, which is what org.json's opt* did.
        val o = jsonObjectOf("""{"a": null}""")
        assertEquals("", o.optString("a"))
        assertTrue(!o.has("a"))
    }

    @Test
    fun wrongTypeReturnsTheDefault() {
        val o = jsonObjectOf("""{"n": "not-a-number"}""")
        assertEquals(0, o.optInt("n"))
        assertTrue(o.optDouble("n").isNaN())
    }

    @Test
    fun arrayIsNullCoversNullAndPastTheEnd() {
        val a = jsonArrayOf("""[1, null]""")
        assertTrue(!a.isNull(0))
        assertTrue(a.isNull(1))
        assertTrue(a.isNull(2)) // off the end
    }
}

class TraceStoreParsingTest {

    @Test
    fun parsesTheModernFivePointFormat() {
        val line = """[[50.8,3.2,1700000000000,42.5,-12.3],[50.9,3.3,1700000001000,44.0,8.1]]"""
        val points = TraceStore.parsePoints(line)!!
        assertEquals(2, points.size)
        assertEquals(50.8, points[0].at.lat)
        assertEquals(1700000000000L, points[0].timeMs)
        assertEquals(42.5, points[0].speedKmh)
        assertEquals(-12.3, points[0].leanDeg)
    }

    @Test
    fun pointsWrittenBeforeTheTailExistedStillRead() {
        // Two-element points predate speed/lean entirely; they must come back
        // as "unknown" rather than failing the whole line.
        val points = TraceStore.parsePoints("""[[50.8,3.2],[50.9,3.3]]""")!!
        assertEquals(2, points.size)
        assertEquals(-1L, points[0].timeMs)
        assertEquals(0.0, points[0].speedKmh)
        assertNull(points[0].leanDeg)
    }

    @Test
    fun nullLeanMeansAVehicleThatDoesNotMeasureIt() {
        val points = TraceStore.parsePoints(
            """[[50.8,3.2,1,10.0,null],[50.9,3.3,2,11.0,null]]""")!!
        assertNull(points[0].leanDeg)
    }

    @Test
    fun linesTooShortOrMalformedAreSkippedNotFatal() {
        assertNull(TraceStore.parsePoints("""[[50.8,3.2]]"""))   // one point
        assertNull(TraceStore.parsePoints("not json"))
        // parseLines is fed a friend's file as well as our own, so one bad
        // line must not take the rest with it.
        val lines = listOf("""[[50.8,3.2],[50.9,3.3]]""", "garbage")
        assertEquals(1, TraceStore.parseLines(lines).size)
    }
}

class MaxSpeedParsingTest {

    @Test
    fun plainNumbersAndUnits() {
        assertEquals(50.0, RoadRoulette.parseMaxSpeed("50"))
        assertEquals(30.0, RoadRoulette.parseMaxSpeed("30 km/h"))
        assertEquals(30.0, RoadRoulette.parseMaxSpeed("30kmh"))
        assertEquals(48.2802, RoadRoulette.parseMaxSpeed("30 mph")!!, absoluteTolerance = 0.001)
    }

    @Test
    fun zonesAndImplicitUrban() {
        assertEquals(30.0, RoadRoulette.parseMaxSpeed("NL:zone30"))
        assertEquals(50.0, RoadRoulette.parseMaxSpeed("BE:urban"))
        assertEquals(20.0, RoadRoulette.parseMaxSpeed("DE:living_street"))
    }

    @Test
    fun anythingAmbiguousRefuses() {
        // Showing the wrong limit is worse than showing none, so country
        // :rural (80 in NL, 100 in DE) and the signalled/variable values all
        // have to come back null.
        assertNull(RoadRoulette.parseMaxSpeed("none"))
        assertNull(RoadRoulette.parseMaxSpeed("signals"))
        assertNull(RoadRoulette.parseMaxSpeed("variable"))
        assertNull(RoadRoulette.parseMaxSpeed("DE:rural"))
        assertNull(RoadRoulette.parseMaxSpeed("walk"))
    }
}

class NavEngineTest {

    /**
     * A straight line north: 0.01° of latitude per step, four steps. Along a
     * meridian the engine's flat-earth approximation is exact by construction
     * — one degree of latitude *is* the 111_320 m it uses — so the lengths
     * below are arithmetic rather than transcribed from a run. They are still
     * compared with a tolerance: the engine sums segments in order, and asking
     * float arithmetic for an exact total is how a correct test goes red on
     * another platform.
     */
    private val straightLine = (0..4).map { LatLon(50.0 + it * 0.01, 3.0) }
    private val straightLineMeters = 4 * 0.01 * 111_320.0

    /// A straight 1 km line east, with one turn instruction at its midpoint.
    private fun route(): RouteResult {
        val polyline = (0..10).map { LatLon(50.0, 3.0 + it * 0.001) }
        return RouteResult(
            polyline = polyline,
            waypoints = emptyList(),
            distanceMeters = null,
            instructions = listOf(
                NavInstruction("Turn right", 500.0, sign = 2, startIndex = 5, endIndex = 6),
            ),
        )
    }

    @Test
    fun progressAtTheStartHasTheWholeRouteLeft() {
        val p = NavEngine.progress(route(), LatLon(50.0, 3.0))!!
        assertTrue(p.offRouteMeters < 1.0)
        assertEquals("Turn right", p.nextInstruction?.text)
        assertTrue(p.remainingMeters > 600.0, "got ${p.remainingMeters}")
        assertEquals(p.routeMeters, p.remainingMeters, absoluteTolerance = 1.0)
    }

    @Test
    fun offRouteDistanceIsMeasuredToTheLineNotTheVertices() {
        // Beside the midpoint of a segment, not near any vertex.
        val p = NavEngine.progress(route(), LatLon(50.001, 3.0045))!!
        assertTrue(p.offRouteMeters > 100.0, "got ${p.offRouteMeters}")
        assertTrue(p.offRouteMeters < 120.0, "got ${p.offRouteMeters}")
    }

    @Test
    fun progressCarriesTheSnappedPointAndTheSegmentBearing() {
        // Beside the midpoint of a segment, 111 m north of an east-running road:
        // the snap lands *on* the line at the same longitude, and the bearing is
        // the road's rather than the rider's.
        val p = NavEngine.progress(route(), LatLon(50.001, 3.0045))!!
        assertEquals(50.0, p.snappedAt.lat, absoluteTolerance = 1e-6)
        assertEquals(3.0045, p.snappedAt.lon, absoluteTolerance = 1e-6)
        assertEquals(90.0, p.segmentBearingDeg!!, absoluteTolerance = 0.5)
    }

    @Test
    fun aRepeatedRoutePointHasNoBearingRatherThanNorth() {
        // Routers do emit the same point twice. A zero-length segment has no
        // direction, and calling that 0.0 would swing a heading-up camera to
        // north on a road running any other way.
        val doubled = RouteResult(
            polyline = listOf(LatLon(50.0, 3.0), LatLon(50.0, 3.0)),
            waypoints = emptyList(),
            distanceMeters = null,
        )
        val p = NavEngine.progress(doubled, LatLon(50.0, 3.0))!!
        assertNull(p.segmentBearingDeg)
        assertEquals(50.0, p.snappedAt.lat, absoluteTolerance = 1e-9)
    }

    @Test
    fun tooShortToFollow() {
        val degenerate = RouteResult(
            polyline = listOf(LatLon(50.0, 3.0)),
            waypoints = emptyList(),
            distanceMeters = null,
        )
        assertNull(NavEngine.progress(degenerate, LatLon(50.0, 3.0)))
    }

    /**
     * The issue's own case (#1013): 10 km of town in 20 min, then 50 km of
     * motorway in 30 min, as one straight 60 km line north with a vertex per km.
     */
    private fun townThenMotorway(townMs: Long? = 20 * 60_000L): RouteResult {
        val kmDeg = 1_000.0 / 111_320.0 // a kilometre of latitude, exact for the engine
        return RouteResult(
            polyline = (0..60).map { LatLon(50.0 + it * kmDeg, 3.0) },
            waypoints = emptyList(),
            distanceMeters = 60_000.0,
            instructions = listOf(
                NavInstruction("Continue", 10_000.0, 0, startIndex = 0, endIndex = 10, timeMs = townMs),
                NavInstruction("Keep right", 50_000.0, 7, startIndex = 10, endIndex = 60, timeMs = 30 * 60_000L),
                NavInstruction("Arrive", 0.0, 4, startIndex = 60, endIndex = 60, timeMs = 0L),
            ),
            timeMs = 50 * 60_000L,
        )
    }

    @Test
    fun remainingTimeFollowsEachInstructionsOwnTime() {
        val route = townThenMotorway()
        val start = NavEngine.progress(route, route.polyline[0])!!
        assertEquals(50.0, start.remainingTimeMs!! / 60_000.0, 0.01)
        // Town done: the motorway's 30 min, not the average's 41.7.
        val motorway = NavEngine.progress(route, route.polyline[10])!!
        assertEquals(30.0, motorway.remainingTimeMs!! / 60_000.0, 0.01)
        // Halfway through town: half its time plus all of the motorway's.
        val town = NavEngine.progress(route, route.polyline[5])!!
        assertEquals(40.0, town.remainingTimeMs!! / 60_000.0, 0.01)
        // Halfway along the motorway, pro rata within that instruction.
        val midway = NavEngine.progress(route, route.polyline[35])!!
        assertEquals(15.0, midway.remainingTimeMs!! / 60_000.0, 0.01)
        val end = NavEngine.progress(route, route.polyline.last())!!
        assertEquals(0L, end.remainingTimeMs)
    }

    @Test
    fun remainingTimeFallsBackToTheRouteAverageWhenAnInstructionHasNoTime() {
        val route = townThenMotorway(townMs = null)
        val motorway = NavEngine.progress(route, route.polyline[10])!!
        assertEquals(50.0 * 50 / 60, motorway.remainingTimeMs!! / 60_000.0, 0.01)
    }

    @Test
    fun remainingTimeIsUnknownWithoutAnyTime() {
        assertNull(NavEngine.progress(route(), LatLon(50.0, 3.0))!!.remainingTimeMs)
    }

    @Test
    fun cameraZoomStaysWithinTwoLevelsOfTheUsersChoice() {
        val base = 16.0
        val stopped = NavEngine.cameraZoom(base, speedMps = 0.0, distanceToTurnMeters = 1e9)
        val motorway = NavEngine.cameraZoom(base, speedMps = 35.0, distanceToTurnMeters = 1e9)
        assertTrue(stopped in (base - 2.0)..(base + 2.0))
        assertTrue(motorway in (base - 2.0)..(base + 2.0))
        // Faster means further out; a turn coming up pulls back in.
        assertTrue(motorway < stopped)
        assertTrue(
            NavEngine.cameraZoom(base, 35.0, distanceToTurnMeters = 50.0) > motorway)
    }

    @Test
    fun cameraZoomsInForAMotorwayExitWhileThereIsStillTimeToSeeIt() {
        val base = 16.0
        // 120 km/h, 150 m before the exit: ~4.5 s out, which 60 m would never catch.
        assertEquals(base + 1.5, NavEngine.cameraZoom(base, 33.3, distanceToTurnMeters = 150.0), 1e-9)
        // ~9 s out it is halfway in, from the highway's base - 1.5 back to base.
        assertEquals(base, NavEngine.cameraZoom(base, 33.3, distanceToTurnMeters = 300.0), 1e-9)
        // Further than 10 s, the highway zoom-out is back.
        assertEquals(base - 1.5, NavEngine.cameraZoom(base, 33.3, distanceToTurnMeters = 400.0), 1e-9)
    }

    @Test
    fun cameraZoomAtCitySpeedIsStillDecidedByMetres() {
        val base = 16.0
        assertEquals(base + 2.0, NavEngine.cameraZoom(base, 6.0, distanceToTurnMeters = 50.0), 1e-9)
        assertEquals(base + 1.25, NavEngine.cameraZoom(base, 6.0, distanceToTurnMeters = 100.0), 1e-9)
        assertEquals(base + 0.5, NavEngine.cameraZoom(base, 6.0, distanceToTurnMeters = 200.0), 1e-9)
    }

    // The geometry the maps fade the driven part of a route with.

    @Test
    fun lengthAddsUpTheSegments() {
        assertEquals(straightLineMeters, NavEngine.lengthMeters(straightLine), absoluteTolerance = 0.5)
        assertEquals(0.0, NavEngine.lengthMeters(emptyList()), absoluteTolerance = 0.0)
        assertEquals(
            0.0, NavEngine.lengthMeters(listOf(LatLon(50.0, 3.0))), absoluteTolerance = 0.0)
    }

    @Test
    fun prefixCutsMidSegment() {
        // An eighth of a four-segment line lands halfway along the first
        // segment, which no vertex sits on — the end point is interpolated.
        val eighth = NavEngine.prefix(straightLine, 0.125)
        assertEquals(2, eighth.size)
        assertEquals(50.005, eighth.last().lat, absoluteTolerance = 1e-9)
        assertEquals(
            straightLineMeters / 8, NavEngine.lengthMeters(eighth), absoluteTolerance = 0.5)
    }

    @Test
    fun prefixKeepsTheVerticesItHasPassed() {
        val half = NavEngine.prefix(straightLine, 0.5)
        assertEquals(50.02, half.last().lat, absoluteTolerance = 1e-9)
        assertEquals(
            straightLineMeters / 2, NavEngine.lengthMeters(half), absoluteTolerance = 0.5)
        // The vertices behind the cut are still in it, in order, so the drawn
        // line follows the road rather than shortcutting across its bends.
        // Only the two the cut is safely past: whether the vertex it lands on
        // is kept or re-emitted as an interpolated copy of itself is down to
        // the last bit of a float, and invisible either way.
        assertEquals(straightLine.take(2), half.take(2))
    }

    @Test
    fun prefixHasNothingToDrawAtTheStart() {
        assertTrue(NavEngine.prefix(straightLine, 0.0).isEmpty())
        assertTrue(NavEngine.prefix(straightLine, -1.0).isEmpty())
        assertTrue(NavEngine.prefix(listOf(LatLon(50.0, 3.0)), 0.5).isEmpty())
        assertTrue(NavEngine.prefix(emptyList(), 0.5).isEmpty())
    }

    @Test
    fun prefixIsTheWholeLineAtTheEnd() {
        for (fraction in listOf(1.0, 2.0)) {
            val whole = NavEngine.prefix(straightLine, fraction)
            assertEquals(straightLine.size, whole.size)
            assertEquals(straightLine.last().lat, whole.last().lat, absoluteTolerance = 1e-9)
            assertEquals(
                straightLineMeters, NavEngine.lengthMeters(whole), absoluteTolerance = 0.5)
        }
    }

    @Test
    fun cutSplitsTheLineInTwoDisjointHalvesThatMeet() {
        val cut = NavEngine.cut(straightLine, 0.3)
        // The whole point: the halves share the cut point and nothing else, so
        // neither can be drawn over a stretch that belongs to the other.
        assertEquals(cut.behind.last(), cut.ahead.first())
        assertEquals(straightLine.first(), cut.behind.first())
        assertEquals(straightLine.last(), cut.ahead.last())
        assertEquals(
            straightLineMeters,
            NavEngine.lengthMeters(cut.behind) + NavEngine.lengthMeters(cut.ahead),
            absoluteTolerance = 0.5,
        )
        assertEquals(
            straightLineMeters * 0.3, NavEngine.lengthMeters(cut.behind), absoluteTolerance = 0.5)
        // No vertex of the line is in both halves.
        assertTrue(cut.behind.dropLast(1).none { it in cut.ahead })
    }

    @Test
    fun cutOnAVertexDoesNotRepeatItInTheAheadHalf() {
        // Two equal segments, so half way is exactly the middle vertex.
        val line = listOf(LatLon(0.0, 0.0), LatLon(0.0, 1.0), LatLon(0.0, 2.0))
        val cut = NavEngine.cut(line, 0.5)
        assertEquals(line.take(2), cut.behind)
        assertEquals(line.drop(1), cut.ahead)
    }

    @Test
    fun cutGivesTheWholeLineToWhicheverSideOwnsIt() {
        // Nothing driven: it is all still ahead, and there is no behind to draw.
        assertTrue(NavEngine.cut(straightLine, 0.0).behind.isEmpty())
        assertEquals(straightLine, NavEngine.cut(straightLine, 0.0).ahead)
        // Finished: all behind, and the ahead half is not a one-point stub.
        assertEquals(straightLine.size, NavEngine.cut(straightLine, 1.0).behind.size)
        assertTrue(NavEngine.cut(straightLine, 1.0).ahead.isEmpty())
        // Not a line at all.
        assertTrue(NavEngine.cut(listOf(LatLon(50.0, 3.0)), 0.5).behind.isEmpty())
        assertTrue(NavEngine.cut(emptyList(), 0.5).ahead.isEmpty())
    }

    @Test
    fun advanceSnapsThePositionOntoTheLine() {
        // Beside the line at its midpoint: the snapped point is the tail's far
        // end, so it has to land *on* the line, not beside it.
        val a = NavEngine.advance(straightLine, LatLon(50.02, 3.001), null)
        assertEquals(3.0, a.at.lon, absoluteTolerance = 1e-9)
        assertEquals(50.02, a.at.lat, absoluteTolerance = 1e-6)
        assertEquals(0.5, a.fraction, absoluteTolerance = 1e-3)
        assertEquals(straightLineMeters, a.lineMeters, absoluteTolerance = 0.5)
        // Mid-segment, so the snap interpolates rather than picking a vertex.
        val mid = NavEngine.advance(straightLine, LatLon(50.005, 3.0), null)
        assertEquals(50.005, mid.at.lat, absoluteTolerance = 1e-6)
        assertEquals(0, mid.index)
    }

    @Test
    fun advanceOnlyEverMovesForwardAlongTheLine() {
        // A line that doubles back on itself: the second half rides the first
        // half's tarmac in reverse, which is what makes a global nearest-point
        // search pick the wrong leg. Continuing from a snap on the outbound leg
        // must stay on it.
        val outAndBack = (0..4).map { LatLon(50.0 + it * 0.01, 3.0) } +
            (3 downTo 0).map { LatLon(50.0 + it * 0.01, 3.0) }
        val outbound = NavEngine.advance(outAndBack, LatLon(50.015, 3.0), null)
        assertEquals(1, outbound.index)
        // The same tarmac, further on — and just as near the return leg, which
        // is what a global search gets wrong. Continued from the outbound snap
        // it stays outbound.
        val next = NavEngine.advance(outAndBack, LatLon(50.025, 3.0), outbound)
        assertEquals(2, next.index)
        assertTrue(next.meters > outbound.meters)
        // And the window never walks backwards past the vertex it opened on.
        val behind = NavEngine.advance(outAndBack, LatLon(50.0, 3.0), next)
        assertTrue(behind.meters >= outbound.meters)
    }

    /** #1084: out and back on one road, 20 m between vertices, so the window
     *  reaches the return leg from 100 m before the turnaround. A fix a metre
     *  or two behind the last snap is as near the return leg as its own; it
     *  is jitter, or a predicted marker overshooting as the rider slows, and
     *  must not throw the snap across the turnaround. */
    private val shortOutAndBack = (0..10).map { LatLon(50.0 + it * 0.00018, 3.0) } +
        (9 downTo 0).map { LatLon(50.0 + it * 0.00018, 3.0) }
    private val metrePerLon = 111_320.0 * kotlin.math.cos(50.0 * kotlin.math.PI / 180.0)

    @Test
    fun advanceDoesNotCrossATurnaroundOnAFixJustBehindTheSnap() {
        val turnaround = NavEngine.lengthMeters(shortOutAndBack.take(11))
        val from = NavEngine.advance(shortOutAndBack, LatLon(50.0 + 5.5 * 0.00018, 3.0), null)
        assertEquals(5, from.index)
        for (back in listOf(0.6, 1.0, 2.0, 5.0)) {
            val fix = LatLon(from.at.lat - back / 111_320.0, 3.0)
            val a = NavEngine.advance(shortOutAndBack, fix, from)
            assertTrue(a.meters < turnaround, "$back m behind, placed ${a.meters - turnaround} m past the turnaround")
            assertTrue(a.meters >= from.meters, "$back m behind, snap went back to ${a.meters}")
        }
    }

    @Test
    fun advanceDoesNotCrossATurnaroundOnAFixJustBehindTheSnapOffToOneSide() {
        val turnaround = NavEngine.lengthMeters(shortOutAndBack.take(11))
        val from = NavEngine.advance(shortOutAndBack, LatLon(50.0 + 5.5 * 0.00018, 3.0 + 3.0 / metrePerLon), null)
        for (back in listOf(1.0, 2.0, 5.0)) {
            val fix = LatLon(from.at.lat - back / 111_320.0, 3.0 + 3.0 / metrePerLon)
            val a = NavEngine.advance(shortOutAndBack, fix, from)
            assertTrue(a.meters < turnaround, "$back m behind 3 m off, placed ${a.meters - turnaround} m past the turnaround")
        }
    }

    @Test
    fun advanceStillTakesTheReturnLegOnceRoundTheTurnaround() {
        val turnaround = NavEngine.lengthMeters(shortOutAndBack.take(11))
        // A metre short of the turnaround, then 3 m back on the way home: the
        // rider turned, and the return leg is where they are.
        val from = NavEngine.advance(shortOutAndBack, LatLon(50.0 + 10 * 0.00018 - 1.0 / 111_320.0, 3.0), null)
        val back = NavEngine.advance(shortOutAndBack, LatLon(from.at.lat - 3.0 / 111_320.0, 3.0), from)
        assertEquals(turnaround + 4.0, back.meters, absoluteTolerance = 0.5)
        // Turned well short of it, the rider is placed on the return leg once
        // they have ridden back further than they fell short.
        val early = NavEngine.advance(shortOutAndBack, LatLon(50.0 + 9.5 * 0.00018, 3.0), null)
        val gone = NavEngine.advance(shortOutAndBack, LatLon(early.at.lat - 30.0 / 111_320.0, 3.0), early)
        assertTrue(gone.meters > turnaround, "30 m back from 10 m short: ${gone.meters - turnaround}")
    }

    /** An out-and-back of [n] vertices [spacing] m apart, due north. */
    private fun outAndBack(n: Int, spacing: Double): List<LatLon> {
        val step = spacing / 111_320.0
        return (0..n).map { LatLon(50.0 + it * step, 3.0) } + (n - 1 downTo 0).map { LatLon(50.0 + it * step, 3.0) }
    }

    @Test
    fun advanceHoldsAFixBehindTheVertexItsSnapJustPassed() {
        // A few metres past a vertex, a fix behind it is nearest the segment
        // before, which the window does not search.
        val line = outAndBack(10, 20.0)
        val turnaround = 200.0
        val from = NavEngine.advance(line, LatLon(50.0 + 140.7 / 111_320.0, 3.0), null)
        assertEquals(7, from.index)
        for ((back, off) in listOf(2.0 to 0.0, 5.0 to 3.0, 15.0 to 0.0)) {
            val fix = LatLon(from.at.lat - back / 111_320.0, 3.0 + off / metrePerLon)
            val a = NavEngine.advance(line, fix, from)
            assertTrue(a.meters < turnaround, "$back m back $off m off: ${a.meters - turnaround} m past the turnaround")
        }
    }

    @Test
    fun advanceHoldsThroughStandstillJitterOnDenseVertices() {
        // 5 m vertices, 30 m short of the turnaround, 1.5 m of jitter each way
        // for 200 fixes over 50 runs, each continued from the last as the marker loop does.
        val line = outAndBack(40, 5.0)
        val turnaround = 200.0
        val stand = LatLon(50.0 + 170.0 / 111_320.0, 3.0)
        for (seed in 0 until 50) {
            val random = kotlin.random.Random(seed)
            var a = NavEngine.advance(line, stand, null)
            repeat(200) {
                val fix = LatLon(
                    stand.lat + (random.nextDouble() * 3.0 - 1.5) / 111_320.0,
                    stand.lon + (random.nextDouble() * 3.0 - 1.5) / metrePerLon,
                )
                a = NavEngine.advance(line, fix, a)
                assertTrue(a.meters < turnaround, "seed $seed fix $it: ${a.meters - turnaround} m past the turnaround")
            }
        }
    }

    @Test
    fun advanceReachesTheReturnLegAfterAnEarlyUTurn() {
        // Turned 100 m short of the turnaround on 20 m vertices, and 50 m short
        // on 10 m ones, then ridden back in 4 m steps: once well behind where
        // the snap stopped, the rider is on the return leg.
        for ((spacing, short) in listOf(20.0 to 100.0, 10.0 to 50.0)) {
            val n = 20
            val line = outAndBack(n, spacing)
            val turnaround = n * spacing
            val turnedAt = turnaround - short
            var a = NavEngine.advance(line, LatLon(50.0, 3.0), null)
            for (m in 0..turnedAt.toInt() step 4) a = NavEngine.advance(line, LatLon(50.0 + m / 111_320.0, 3.0), a)
            for (back in 4..40 step 4) {
                a = NavEngine.advance(line, LatLon(50.0 + (turnedAt - back) / 111_320.0, 3.0), a)
            }
            assertEquals(turnaround + short + 40.0, a.meters, absoluteTolerance = 4.5, "$spacing m vertices, $short m short")
        }
    }

    @Test
    fun aFullSearchReseedTakesTheNearestLegNotTheEarliest() {
        // #1084 review: the earliest-wins margin is for the window only. A
        // reseed (no from) on the way back, a fraction of a metre nearer the
        // return leg's lane, must land on the return leg as on main, and the
        // window must carry on homeward from there.
        val step = 20.0 / 111_320.0
        val lane = 0.6 / metrePerLon
        val line = (0..10).map { LatLon(50.0 + it * step, 3.0) } +
            (9 downTo 0).map { LatLon(50.0 + it * step, 3.0 + lane) }
        val turnaround = NavEngine.lengthMeters(line.take(11))
        val seed = NavEngine.advance(line, LatLon(50.0 + 5.5 * step, 3.0 + 0.5 / metrePerLon), null)
        assertTrue(seed.meters > turnaround, "reseeded ${seed.meters - turnaround} m from the turnaround")
        assertEquals(turnaround + 90.0, seed.meters, absoluteTolerance = 0.5)
        val on = NavEngine.advance(line, LatLon(50.0 + 4.5 * step, 3.0 + 0.5 / metrePerLon), seed)
        assertEquals(turnaround + 110.0, on.meters, absoluteTolerance = 0.5)
    }

    @Test
    fun aFixPastACornerSnapsToTheRoadAfterIt() {
        // #1084 x #1068: rode straight on past a left turn. Past the corner
        // both segments' nearest point is the corner itself, or the next one
        // is nearer by a hair, so the earliest-wins margin kept the snap on
        // the road before it, whose bearing matches the rider's: the heading
        // check never saw them leave.
        val east = 300.0 / metrePerLon
        val line = listOf(LatLon(50.0, 3.0), LatLon(50.0, 3.0 + east), LatLon(50.0 + 300.0 / 111_320.0, 3.0 + east))
        val from = NavEngine.advance(line, LatLon(50.0, 3.0 + 290.0 / metrePerLon), null)
        assertEquals(0, from.index)
        for (north in listOf(-1.0, 0.0, 1.0)) {
            val fix = LatLon(50.0 + north / 111_320.0, 3.0 + 320.0 / metrePerLon)
            assertEquals(1, NavEngine.advance(line, fix, from).index, "20 m past the corner, $north m north")
        }
    }

    @Test
    fun aFixPastACornerWithARepeatedVertexSnapsToTheRoadAfterIt() {
        // GPX imports repeat points: the corner twice. The zero-length segment
        // between them has no bearing, and must not be where the snap lands.
        val east = 300.0 / metrePerLon
        val corner = LatLon(50.0, 3.0 + east)
        val line = listOf(LatLon(50.0, 3.0), corner, corner, LatLon(50.0 + 300.0 / 111_320.0, 3.0 + east))
        val from = NavEngine.advance(line, LatLon(50.0, 3.0 + 290.0 / metrePerLon), null)
        assertEquals(0, from.index)
        for (north in listOf(-1.0, 0.0, 1.0)) {
            val a = NavEngine.advance(line, LatLon(50.0 + north / 111_320.0, 3.0 + 320.0 / metrePerLon), from)
            assertEquals(2, a.index, "20 m past the corner, $north m north")
            assertEquals(0.0, a.bearingDeg!!, absoluteTolerance = 1.0)
        }
    }

    @Test
    fun aRepeatedTurnaroundVertexStillKeepsTheOutboundLegOnATie() {
        // The turnaround twice: a fix just past it, before the rider turned,
        // stays on the way out, on a segment with a bearing.
        val tip = shortOutAndBack[10]
        val line = shortOutAndBack.take(11) + tip + shortOutAndBack.drop(11)
        val turnaround = NavEngine.lengthMeters(shortOutAndBack.take(11))
        // Reached through the window: a full search on the tie may seed either leg.
        val seed = NavEngine.advance(line, LatLon(50.0 + 5.5 * 0.00018, 3.0), null)
        val from = NavEngine.advance(line, LatLon(tip.lat - 1.0 / 111_320.0, 3.0), seed)
        assertEquals(9, from.index)
        val a = NavEngine.advance(line, LatLon(tip.lat + 1.0 / 111_320.0, 3.0), from)
        assertEquals(9, a.index)
        assertEquals(0.0, a.bearingDeg!!, absoluteTolerance = 1.0)
        assertTrue(a.meters <= turnaround + 0.01, "${a.meters - turnaround} m past the turnaround")
    }

    @Test
    fun aWindowOfOnlyRepeatedPointsMeasuresHowFarOffTheRiderIs() {
        val p = LatLon(50.0, 3.0)
        val line = List(NavEngine.ADVANCE_SEGMENTS + 2) { p } + LatLon(50.01, 3.0)
        val from = NavEngine.Along(index = 0, at = p, meters = 0.0, lineMeters = 1113.2, bearingDeg = null)
        val a = NavEngine.advance(line, LatLon(50.0, 3.0 + 10.0 / metrePerLon), from)
        assertEquals(10.0, a.offRouteMeters, absoluteTolerance = 0.01)
        assertEquals(p, a.at)
    }

    @Test
    fun advanceReportsHowFarOffItsOwnLegTheRiderIs() {
        // Out and back on two lanes 71 m apart, long enough that the window
        // cannot see the return leg from the outbound one. Standing on the
        // return leg, `progress` — a global nearest-point search — calls this
        // on route, because the *other* leg is under the rider's feet. The
        // windowed snap is still on the outbound leg and says so, which is the
        // only honest answer for anything drawing a marker at that snap.
        val loop = (0..40).map { LatLon(50.0 + it * 0.001, 3.0) } +
            (39 downTo 0).map { LatLon(50.0 + it * 0.001, 3.001) }
        val pos = LatLon(50.02, 3.001)
        val route = RouteResult(polyline = loop, waypoints = emptyList(), distanceMeters = null)
        assertTrue(
            NavEngine.progress(route, pos)!!.offRouteMeters < 5.0,
            "the global snap should land on the return leg",
        )
        val outbound = NavEngine.advance(loop, LatLon(50.001, 3.0), null)
        val windowed = NavEngine.advance(loop, pos, outbound)
        assertTrue(
            windowed.offRouteMeters > 60.0,
            "the windowed snap is still on the outbound leg: got ${windowed.offRouteMeters}",
        )
    }

    @Test
    fun advanceTurnsItsBearingWithTheRoadThroughACorner() {
        // North, then a right angle east. A corner is what the camera and the
        // marker's nose are judged on: each has to read the leg it is actually
        // on, not an average of the two or the leg it came from.
        val corner = (0..2).map { LatLon(50.0 + it * 0.01, 3.0) } +
            (1..2).map { LatLon(50.02, 3.0 + it * 0.01) }
        val before = NavEngine.advance(corner, LatLon(50.015, 3.0), null)
        assertEquals(0.0, before.bearingDeg!!, absoluteTolerance = 0.5)
        // Continued from the snap before the corner, so it is the windowed
        // search that has to walk round it.
        val after = NavEngine.advance(corner, LatLon(50.02, 3.015), before)
        assertEquals(90.0, after.bearingDeg!!, absoluteTolerance = 0.5)
    }

    @Test
    fun advanceClosesAGapItCannotSeeInOneStep() {
        // A resumed app: the position jumps far beyond the window. Each call
        // walks a window's worth, so a few frames close it rather than stalling
        // the seam where the app went to sleep.
        val long = (0..200).map { LatLon(50.0 + it * 0.001, 3.0) }
        var a = NavEngine.advance(long, LatLon(50.0, 3.0), null)
        val oneStep = NavEngine.advance(long, LatLon(50.19, 3.0), a)
        // One window is not enough to see it…
        assertTrue(oneStep.fraction < 0.2)
        // …but a handful of frames is, rather than the seam stalling where the
        // app went to sleep.
        repeat(16) { a = NavEngine.advance(long, LatLon(50.19, 3.0), a) }
        assertEquals(0.95, a.fraction, absoluteTolerance = 0.02)
    }

    @Test
    fun advanceSaysWhenThePositionIsBeyondItsWindow() {
        val long = (0..200).map { LatLon(50.0 + it * 0.001, 3.0) }
        val start = NavEngine.advance(long, LatLon(50.0, 3.0), null)
        // Far beyond: the snap clamps at the window's end and says so, and the
        // fresh search the marker loop does next lands where the rider is.
        val clamped = NavEngine.advance(long, LatLon(50.19, 3.0), start)
        assertTrue(clamped.beyondWindow)
        val fresh = NavEngine.advance(long, LatLon(50.19, 3.0), null)
        assertFalse(fresh.beyondWindow)
        assertEquals(0.95, fresh.fraction, absoluteTolerance = 0.02)
        // Inside the window: a snap, not a clamp.
        assertFalse(NavEngine.advance(long, LatLon(50.005, 3.0), start).beyondWindow)
        // Past the end of the line with the window reaching it: the clamp is
        // the destination, not a window running short.
        val nearEnd = NavEngine.advance(long, LatLon(50.195, 3.0), null)
        assertFalse(NavEngine.advance(long, LatLon(50.3, 3.0), nearEnd).beyondWindow)
    }

    @Test
    fun advanceDoesNotDriftAcrossThousandsOfFrames() {
        // A 24 km road running north-east from 51°N, ~600 m between vertices,
        // walked at 30 m/s and 60 frames a second — the marker loop's real
        // cadence over a plausible motorway leg, 39 000 frames of it.
        //
        // Diagonal on purpose, and this is the whole test: [segmentMeters]
        // scales longitude by the cosine of its own midpoint latitude, so a
        // part-segment and its whole are scaled by different numbers only when
        // the segment changes both. Due north or due east, the residual below
        // is identically zero and a fixture on either would pass whatever this
        // code did.
        val segments = 40
        val line = (0..segments).map { LatLon(51.0 + it * 0.004, 4.0 + it * 0.006) }
        // The line is straight in lat/lon, so a point on it is one parameter.
        val perMeter = segments / NavEngine.lengthMeters(line)
        fun at(metres: Double) = (metres * perMeter).let {
            LatLon(51.0 + it * 0.004, 4.0 + it * 0.006)
        }
        val frames = 39_000
        var walked = NavEngine.advance(line, line.first(), null)
        for (frame in 1..frames) walked = NavEngine.advance(line, at(frame * 0.5), walked)

        // Carrying the window's base from frame to frame has to land exactly
        // where a fresh, un-carried search lands. It used to be *recovered*
        // instead, by subtracting a part-segment back off the running total,
        // and that residual is one-signed: sixty times a second over this line
        // it walked the seam ~53 m off the rider — behind, heading north, and
        // ahead heading south, where it dims road not yet ridden.
        val fresh = NavEngine.advance(line, at(frames * 0.5), null)
        assertEquals(fresh.meters, walked.meters, absoluteTolerance = 0.01)
        // And it really did walk the line rather than sitting at the start.
        assertTrue(walked.meters > 19_000.0)
    }

    @Test
    fun drivenFractionIsRemainingTheOtherWayRound() {
        fun progress(remaining: Double, routeMeters: Double) = NavEngine.Progress(
            offRouteMeters = 0.0,
            snappedAt = LatLon(50.0, 3.0),
            segmentBearingDeg = null,
            nextInstruction = null,
            distanceToTurnMeters = remaining,
            remainingMeters = remaining,
            routeMeters = routeMeters,
            remainingTimeMs = null,
            speedLimitKmh = null,
        )
        assertEquals(0.0, progress(1000.0, 1000.0).drivenFraction, absoluteTolerance = 1e-9)
        assertEquals(0.75, progress(250.0, 1000.0).drivenFraction, absoluteTolerance = 1e-9)
        assertEquals(1.0, progress(0.0, 1000.0).drivenFraction, absoluteTolerance = 1e-9)
        // A route with no measurable length can't have been driven along.
        assertEquals(0.0, progress(0.0, 0.0).drivenFraction, absoluteTolerance = 1e-9)
    }
}

class ExploredAreaTest {

    @Test
    fun aDrivenRoadMakesItsOwnCellExplored() {
        val area = ExploredArea(listOf(listOf(LatLon(50.8, 3.2), LatLon(50.801, 3.201))))
        assertTrue(area.isExplored(LatLon(50.8, 3.2)))
    }

    @Test
    fun somewhereElseEntirelyIsNot() {
        val area = ExploredArea(listOf(listOf(LatLon(50.8, 3.2), LatLon(50.801, 3.201))))
        assertTrue(!area.isExplored(LatLon(51.5, 4.9)))
    }

    @Test
    fun noTracesMeansNothingIsExplored() {
        assertTrue(!ExploredArea(emptyList()).isExplored(LatLon(50.8, 3.2)))
    }
}

/**
 * [roundaboutTurnDeg] reads the exit direction off the route polyline — the
 * signal the phone's roundabout glyph is drawn to. Synthetic lines along a
 * meridian / parallel so the bearings are exact by construction. Steps are
 * ~33 m so the 25 m sampling on each side clears one segment.
 */
class RoundaboutTurnTest {

    // idx 0..2 approach north, 2..4 the island arc, 4..6 the exit.
    private fun line(exit: List<LatLon>) = listOf(
        LatLon(0.0000, 0.0), LatLon(0.0003, 0.0), LatLon(0.0006, 0.0),
        LatLon(0.00063, 0.0), LatLon(0.00065, 0.0),
    ) + exit

    @Test
    fun straightThroughIsZero() {
        val l = line(listOf(LatLon(0.0009, 0.0), LatLon(0.0012, 0.0)))
        assertEquals(0.0, roundaboutTurnDeg(l, 2, 4)!!, 1.0)
    }

    @Test
    fun exitRightIsPositive() {
        val l = line(listOf(LatLon(0.00065, 0.0003), LatLon(0.00065, 0.0006)))
        assertEquals(90.0, roundaboutTurnDeg(l, 2, 4)!!, 2.0)
    }

    @Test
    fun exitLeftIsNegative() {
        val l = line(listOf(LatLon(0.00065, -0.0003), LatLon(0.00065, -0.0006)))
        assertEquals(-90.0, roundaboutTurnDeg(l, 2, 4)!!, 2.0)
    }

    @Test
    fun tooShortToSampleReturnsNull() {
        assertNull(roundaboutTurnDeg(listOf(LatLon(0.0, 0.0), LatLon(0.001, 0.0)), 0, 1))
    }

    @Test
    fun badIndicesReturnNull() {
        val l = line(listOf(LatLon(0.0009, 0.0)))
        assertNull(roundaboutTurnDeg(l, 4, 2))
        assertNull(roundaboutTurnDeg(l, 0, 99))
    }
}

/**
 * A GraphHopper roundabout instruction's `interval` ends at the *next* maneuver,
 * not where the route leaves the ring — so [RoutingClient.parseRoute] has to take
 * the exit point from the `roundabout` path detail instead. Geometry: approach
 * due north, leave due east (a +90° right turn), then the exit road bends back
 * north well past the exit. Reading the turn at `interval[1]` sees the bend and
 * reports ~0°; reading it at the ring exit reports ~90°.
 */
class RoundaboutParseTest {

    private val coords = listOf(
        "[0.0,51.0000]", "[0.0,51.0004]", "[0.0,51.0008]",   // approach + entry (idx 2)
        "[0.0002,51.0009]", "[0.0006,51.0009]",               // ring, then exit (idx 4)
        "[0.0016,51.0009]", "[0.0026,51.0009]",               // exit road, due east
        "[0.0027,51.0018]", "[0.00272,51.0028]", "[0.00272,51.0038]", // bends back north
    ).joinToString(",")

    private fun json(roundaboutDetail: String) = """
        {"paths":[{
          "points":{"type":"LineString","coordinates":[$coords]},
          "instructions":[
            {"text":"At roundabout, take exit 1 onto Test","distance":120,"sign":6,"exit_number":1,"interval":[2,7],"time":14000},
            {"text":"Turn left","distance":40,"sign":-2,"interval":[7,9]},
            {"text":"Arrive","distance":0,"sign":4,"interval":[9,9],"time":0}
          ],
          "details":{"roundabout":[$roundaboutDetail]}
        }]}
    """.trimIndent()

    @Test
    fun exitAngleComesFromTheRingExitNotTheNextManeuver() {
        val route = RoutingClient.parseRoute(json("[0,2,false],[2,4,true],[4,9,false]"))
        val turn = route.instructions.first { it.sign == 6 }.roundaboutTurnDeg!!
        assertEquals(90.0, turn, 6.0, "right-turn exit should read ~+90°, got $turn")
    }

    @Test
    fun withoutTheDetailItFallsBackToTheInstructionInterval() {
        // interval[1] sits on the northbound bend, so the fallback misreads the
        // same right turn as roughly straight-through — the bug this detail fixes.
        val route = RoutingClient.parseRoute(json("[0,9,false]"))
        val turn = route.instructions.first { it.sign == 6 }.roundaboutTurnDeg!!
        assertTrue(turn < 30.0, "fallback reads the bend, not the exit: got $turn")
    }

    @Test
    fun eachInstructionKeepsItsOwnTimeAndAMissingOneStaysUnknown() {
        // #1013: the remaining time is built from these.
        val route = RoutingClient.parseRoute(json("[0,9,false]"))
        assertEquals(listOf(14_000L, null, 0L), route.instructions.map { it.timeMs })
    }

    @Test
    fun anAnswerWithNoPathIsNoRouteNotAConnectionError() {
        // #461: failureText tells these apart by type.
        assertFailsWith<NoRouteException> { RoutingClient.parseRoute("""{"paths":[]}""") }
    }
}

/**
 * [headingQuery] is the GraphHopper `heading` hint a reroute appends so the
 * fresh line continues in the rider's direction of travel instead of opening
 * with a U-turn.
 */
class HeadingQueryTest {

    @Test
    fun noHintIsAnEmptyFragment() {
        assertEquals("", headingQuery(null))
    }

    @Test
    fun theHintCarriesTheDegreesAndThePenalty() {
        assertEquals("&heading=90&heading_penalty=1200", headingQuery(HeadingHint(90.4, 1200)))
    }

    @Test
    fun degreesWrapIntoTheZeroToThreeSixtyRange() {
        assertEquals(10, headingDegInt(370.0))
        assertEquals(350, headingDegInt(-10.0))
        assertEquals(0, headingDegInt(360.0))
    }
}

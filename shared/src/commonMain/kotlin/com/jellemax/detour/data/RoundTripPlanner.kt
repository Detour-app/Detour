package com.jellemax.detour.data

import okio.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Junction-aware curviness scoring.
 *
 * A road's score is the fraction of its length spent in sweeping bends
 * (curve radius 25–300 m). The turn radius is estimated per vertex from the
 * circumcircle of it and its two neighbours. Vertices at or next to a
 * junction node (a node shared with another way, or a way endpoint) are
 * skipped entirely, so a 90° turn at an intersection contributes nothing —
 * only curvature *within* the road counts.
 */
object Curviness {

    fun junctionNodes(ways: List<OverpassWay>): Set<Long> {
        val seen = HashSet<Long>()
        val junctions = HashSet<Long>()
        for (way in ways) {
            for (node in way.nodes) {
                if (node == 0L) continue
                if (!seen.add(node)) junctions.add(node)
            }
            // Way endpoints are OSM split points: treat as junctions to be safe.
            way.nodes.firstOrNull()?.let { junctions.add(it) }
            way.nodes.lastOrNull()?.let { junctions.add(it) }
        }
        junctions.remove(0L)
        return junctions
    }

    fun score(way: OverpassWay, junctions: Set<Long>): Double {
        val pts = way.points
        if (pts.size < 3) return 0.0
        var total = 0.0
        for (i in 0 until pts.size - 1) total += RoadRoulette.distanceMeters(pts[i], pts[i + 1])
        if (total < 500) return 0.0 // stubs can't be judged

        var curvy = 0.0
        for (i in 1 until pts.size - 1) {
            if (way.nodes[i - 1] in junctions ||
                way.nodes[i] in junctions ||
                way.nodes[i + 1] in junctions
            ) continue
            val r = circumradiusMeters(pts[i - 1], pts[i], pts[i + 1])
            if (r in 25.0..300.0) {
                curvy += (RoadRoulette.distanceMeters(pts[i - 1], pts[i]) +
                    RoadRoulette.distanceMeters(pts[i], pts[i + 1])) / 2
            }
        }
        return curvy / total
    }

    /**
     * Bend density of a *routed* polyline: the same 25–300 m radius window as
     * [score], measured over a route the server already returned.
     *
     * [score] works on raw OSM ways and needs the junction node set to skip
     * intersection corners. A route has no node ids, but it carries something
     * better: GraphHopper's own turn instructions. Every real maneuver is one,
     * so skipping the geometry within [JUNCTION_SKIP_METERS] of each one drops
     * exactly the corners that aren't the road being curvy. Points a route
     * passes straight through raise no instruction and are straight anyway.
     */
    fun routeScore(polyline: List<LatLon>, instructions: List<NavInstruction>): Double {
        if (polyline.size < 3) return 0.0
        val nearJunction = BooleanArray(polyline.size)
        for (ins in instructions) {
            if (ins.sign == 0) continue // "continue onto…" bends no road
            markAround(polyline, ins.startIndex, nearJunction)
        }
        var total = 0.0
        var curvy = 0.0
        for (i in 1 until polyline.size - 1) {
            val half = (RoadRoulette.distanceMeters(polyline[i - 1], polyline[i]) +
                RoadRoulette.distanceMeters(polyline[i], polyline[i + 1])) / 2
            total += half
            if (nearJunction[i]) continue
            if (circumradiusMeters(polyline[i - 1], polyline[i], polyline[i + 1]) in 25.0..300.0) {
                curvy += half
            }
        }
        return if (total > 0) curvy / total else 0.0
    }

    /**
     * Same 25-300m circumradius window as [score]/[routeScore], applied to a
     * driven trace instead of an OSM way or a routed polyline (maxke24/Detour#61's
     * twistiness stat). No junction filtering: a driven trace carries neither OSM
     * node ids ([score]'s junction set) nor turn instructions ([routeScore]'s), so
     * real intersections are not excluded — this over-counts town-driving corners
     * as "twisty" relative to the other two callers. Acceptable for a
     * same-trip-to-same-trip comparison; documented rather than solved.
     */
    fun traceScore(points: List<LatLon>): Double {
        if (points.size < 3) return 0.0
        var total = 0.0
        for (i in 0 until points.size - 1) total += RoadRoulette.distanceMeters(points[i], points[i + 1])
        if (total < 500) return 0.0 // too short to judge, same floor as score()

        var curvy = 0.0
        for (i in 1 until points.size - 1) {
            val r = circumradiusMeters(points[i - 1], points[i], points[i + 1])
            if (r in 25.0..300.0) {
                curvy += (RoadRoulette.distanceMeters(points[i - 1], points[i]) +
                    RoadRoulette.distanceMeters(points[i], points[i + 1])) / 2
            }
        }
        return curvy / total
    }

    /**
     * A planned route's twistiness on the same 0..1 scale as a recorded trip's
     * `DrivingStats.twistinessScore` (#442): both go through [traceScore], so
     * the forecast on a spin candidate and the score after riding it compare
     * directly. Not [routeScore], which skips junction corners a trace can't
     * see — that one still decides which loop a moto spin keeps.
     *
     * Null when [route] isn't road geometry. No instructions means it never
     * came from GraphHopper: the backend-sampled fallback loop's straight legs,
     * or a convoy offer's placeholder with no polyline. Scoring straight lines
     * between far-apart waypoints would call any road dead straight.
     */
    fun forecastScore(route: RouteResult): Double? =
        if (route.instructions.isEmpty()) null else traceScore(route.polyline)

    /**
     * 1..[MAX_BENDS] bend icons for a 0..1 twistiness score: equal-width
     * buckets, the owner's call on #442 over hand-picked label cut-offs, so
     * retuning means changing [MAX_BENDS] and nothing else.
     */
    fun bends(score: Double): Int = (score * MAX_BENDS).toInt().coerceIn(0, MAX_BENDS - 1) + 1

    const val MAX_BENDS = 5

    /** Flags every vertex within [JUNCTION_SKIP_METERS] of [index], walking out
     *  in both directions — a maneuver's corner is spread over the vertices
     *  around it, not just the one the instruction points at. */
    private fun markAround(polyline: List<LatLon>, index: Int, out: BooleanArray) {
        if (index !in polyline.indices) return
        out[index] = true
        for (dir in intArrayOf(-1, 1)) {
            var i = index
            var walked = 0.0
            while (walked < JUNCTION_SKIP_METERS) {
                val next = i + dir
                if (next !in polyline.indices) break
                walked += RoadRoulette.distanceMeters(polyline[i], polyline[next])
                out[next] = true
                i = next
            }
        }
    }

    private const val JUNCTION_SKIP_METERS = 25.0

    /** Circumcircle radius of three points, in meters (planar approximation). */
    private fun circumradiusMeters(a: LatLon, b: LatLon, c: LatLon): Double {
        val cosLat = cos(toRadians(b.lat))
        val ax = toRadians(a.lon - b.lon) * 6_371_000.0 * cosLat
        val ay = toRadians(a.lat - b.lat) * 6_371_000.0
        val cx = toRadians(c.lon - b.lon) * 6_371_000.0 * cosLat
        val cy = toRadians(c.lat - b.lat) * 6_371_000.0
        // b is the origin; cross of (b-a) and (c-a)
        val cross = abs((-ax) * (cy - ay) - (-ay) * (cx - ax))
        if (cross < 1e-6) return Double.MAX_VALUE // collinear = straight
        val ab = hypot(ax, ay)
        val bc = hypot(cx, cy)
        val ca = hypot(cx - ax, cy - ay)
        return ab * bc * ca / (2 * cross)
    }
}

/**
 * Plans a round trip through curvy roads: divides the circle into angular
 * sectors, finds the curviest road in each, and returns their midpoints as an
 * ordered loop of waypoints. Navigation between waypoints is left to the
 * user's maps app.
 */
object RoundTripPlanner {

    private const val SECTORS = 6
    private const val MIN_WAYPOINTS = 3
    private const val MIN_CURVY_SCORE = 0.12

    suspend fun plan(
        center: LatLon,
        radiusMeters: Double,
        highwayRegex: String,
        bearingDeg: Double? = null,
    ): List<LatLon> = plan(center, radiusMeters, highwayRegex, bearingDeg, RoadRoulette::fetchRoadsOrThrow)

    /**
     * [plan] with the road fetch passed in, so commonTest can stand in for the backend.
     * [fetchRoads] returns the ways around a point, or throws when the server can't be
     * reached.
     *
     * A sector the server answered with too few roads is skipped. When too few sectors
     * survive, the sentence depends on why (#1021): if every sector failed on the way to the
     * server, the last failure is rethrown as it came, so the rider reads a connection
     * problem; otherwise it is a [SpinFailure] telling them to widen the radius.
     */
    internal suspend fun plan(
        center: LatLon,
        radiusMeters: Double,
        highwayRegex: String,
        bearingDeg: Double?,
        fetchRoads: suspend (center: LatLon, radiusMeters: Double, highwayRegex: String) -> List<OverpassWay>,
    ): List<LatLon> =
        coroutineScope {
            // A loop covers all directions; a bearing just anchors where it starts.
            val startAngle = bearingDeg?.let { toRadians(it) }
                ?: Random.nextDouble(2 * PI)
            val fetchLimit = Semaphore(2) // be polite to the backend
            val sectors = (0 until SECTORS).map { s ->
                async {
                    fetchLimit.withPermit {
                        // Any single-sector failure just skips that sector.
                        try {
                            Result.success(
                                sectorWaypoint(center, radiusMeters,
                                    startAngle + s * 2 * PI / SECTORS, highwayRegex, fetchRoads),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    }
                }
            }.awaitAll()
            val waypoints = sectors.mapNotNull { it.getOrNull() }
            if (waypoints.size < MIN_WAYPOINTS) {
                // No sector got an answer at all: the server, not the area, is the problem.
                if (sectors.all { it.isFailure }) sectors.last().exceptionOrNull()?.let { throw it }
                throw SpinFailure("Not enough roads for a round trip — try a larger radius")
            }
            waypoints
        }

    /**
     * The waypoint for one sector, or null when the server answered and the sector has no
     * usable road. Throws the last fetch failure when no fetch for the sector got an answer.
     */
    private suspend fun sectorWaypoint(
        center: LatLon,
        radiusMeters: Double,
        sectorAngle: Double,
        highwayRegex: String,
        fetchRoads: suspend (LatLon, Double, String) -> List<OverpassWay>,
    ): LatLon? {
        // Jitter within the sector; aim for a ring at 50–85% of the radius so
        // the loop stays inside the circle.
        val bearing = sectorAngle + Random.nextDouble(-0.35, 0.35)
        val distance = radiusMeters * Random.nextDouble(0.5, 0.85)
        val sample = RoadRoulette.offset(center, distance, bearing)

        var lastError: IOException? = null
        var answered = false
        for (searchRadius in listOf(2_000.0, 5_000.0)) {
            val ways = try {
                fetchRoads(sample, searchRadius, highwayRegex)
            } catch (e: IOException) {
                lastError = e
                continue
            }
            answered = true
            chooseRoad(ways)?.let { return it.points[it.points.size / 2] }
        }
        if (!answered) lastError?.let { throw it }
        return null
    }

    /** The road of [ways] to route a sector through, or null when there is none. */
    private fun chooseRoad(ways: List<OverpassWay>): OverpassWay? {
        val junctions = Curviness.junctionNodes(ways)
        val scored = ways.map { it to Curviness.score(it, junctions) }

        val curvy = scored.filter { it.second >= MIN_CURVY_SCORE }
        // No curvy road here; keep the loop shape with the longest road.
        if (curvy.isEmpty()) return scored.maxByOrNull { wayLength(it.first) }?.first
        return weightedRandom(curvy)
    }

    private fun weightedRandom(candidates: List<Pair<OverpassWay, Double>>): OverpassWay {
        val weights = candidates.map { (way, score) -> score * wayLength(way) }
        var pick = Random.nextDouble(weights.sum())
        for (i in candidates.indices) {
            if (pick <= weights[i]) return candidates[i].first
            pick -= weights[i]
        }
        return candidates.last().first
    }

    private fun wayLength(way: OverpassWay): Double {
        var total = 0.0
        for (i in 0 until way.points.size - 1) {
            total += RoadRoulette.distanceMeters(way.points[i], way.points[i + 1])
        }
        return total
    }
}

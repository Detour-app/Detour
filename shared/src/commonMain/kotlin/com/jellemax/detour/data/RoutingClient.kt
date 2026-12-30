package com.jellemax.detour.data

import com.jellemax.detour.data.RoutingServer.routingBase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okio.IOException

/** No routing server is configured, so there is nothing to ask. */
class NoRoutingServerException : IOException("No routing server configured")

/**
 * The routing server answered but has no route to give: no path between the
 * points, or a point off its map. An `IOException` like every other routing
 * failure, so the retry loops that catch those still do, but its own type so
 * `failureText` doesn't send the rider to check a connection that worked.
 */
open class NoRouteException(message: String) : IOException(message)

/**
 * The start or the destination lies off the map the routing server was built
 * from. Its own type because the fix is a different place or another server,
 * not another try: a server that covers one region says this for every
 * request from anywhere else.
 */
class OutsideMapException(message: String) : NoRouteException(message)

/** Whether GraphHopper's 400 [body] says a point is off its map. */
internal fun saysOutsideMap(body: String): Boolean = "out of bounds" in body

/** [saysOutsideMap] about the first point, the start: no destination helps then. */
internal fun saysStartOutsideMap(body: String): Boolean = "Point 0 is out of bounds" in body

data class RouteResult(
    /** Full route geometry (road-following when from GraphHopper). */
    val polyline: List<LatLon>,
    /** Sampled via points for the Google Maps handoff (max 9 supported). */
    val waypoints: List<LatLon>,
    /** Total loop length, if the router reported it. */
    val distanceMeters: Double?,
    /** Turn-by-turn instructions; empty when not from GraphHopper. */
    val instructions: List<NavInstruction> = emptyList(),
    /** Estimated travel time, if the router reported it. */
    val timeMs: Long? = null,
    /** Posted speed limit per polyline segment range, if the router reported it. */
    val speedLimits: List<SpeedLimitSegment> = emptyList(),
)

/** Posted speed limit (km/h) for polyline[fromIndex until toIndex]; null where unknown. */
data class SpeedLimitSegment(val fromIndex: Int, val toIndex: Int, val kmh: Double?)

/** One GraphHopper turn instruction; indices point into the polyline. */
data class NavInstruction(
    val text: String,
    val distanceMeters: Double,
    /**
     * GraphHopper sign code. The full set, because a comment saying "-3..3" is
     * what the iOS arrow table was once written against:
     * -98/-8 U-turn (left), 8 U-turn right, -7/7 keep left/right,
     * -3..3 sharp-left through sharp-right with 0 straight on,
     * 4 finish, 5 via reached, 6 roundabout.
     */
    val sign: Int,
    val startIndex: Int,
    val endIndex: Int,
    /** Roundabout exit to take when [sign] is 6; 0 when not a roundabout. */
    val exitNumber: Int = 0,
    /**
     * For a roundabout ([sign] 6, or -6 "leave the roundabout"): how far the
     * rider's heading turns from the approach to the exit — degrees, negative
     * bears left, positive right, near zero straight on. Measured off the route
     * polyline as it is parsed, null when it can't be (fewer than a segment of
     * road either side, or not a roundabout). GraphHopper's own `turn_angle` is
     * the roundabout's *circulation* direction, not this. Drives the exit spur
     * on the maneuver glyph so it points the way the exit actually leaves.
     */
    val roundaboutTurnDeg: Double? = null,
    /**
     * The router's travel time for this instruction's stretch of road
     * ([startIndex]..[endIndex]); null when it didn't report one. Lets the
     * remaining time follow the road ahead rather than the route's average
     * speed (#1013).
     */
    val timeMs: Long? = null,
)

/**
 * Net heading change across [start]..[end] of [line], degrees in -180..180
 * (negative left, positive right). Sampled a road-segment's length back from the
 * entry and forward from the exit — [spanMeters] — so the tightly spaced
 * vertices a router drops around the island don't swing the answer. Null when
 * the indices are unusable or the polyline is too short to sample either side.
 */
internal fun roundaboutTurnDeg(
    line: List<LatLon>,
    start: Int,
    end: Int,
    spanMeters: Double = 25.0,
): Double? {
    if (start !in line.indices || end !in line.indices || end <= start) return null
    val approach = walk(line, start, spanMeters, forward = false) ?: return null
    val depart = walk(line, end, spanMeters, forward = true) ?: return null
    val inBearing = RoadRoulette.bearingDeg(approach, line[start])
    val outBearing = RoadRoulette.bearingDeg(line[end], depart)
    return ((outBearing - inBearing + 540.0) % 360.0) - 180.0
}

/** The point at least [meters] along [line] from [index], stepping [forward] or
 *  back. Null when that direction runs off the end before covering the distance. */
internal fun walk(line: List<LatLon>, index: Int, meters: Double, forward: Boolean): LatLon? {
    val step = if (forward) 1 else -1
    var i = index
    var covered = 0.0
    while (covered < meters) {
        val next = i + step
        if (next !in line.indices) return null
        covered += RoadRoulette.distanceMeters(line[i], line[next])
        i = next
    }
    return line[i]
}

/**
 * A reroute's "keep going this way" hint for the router: favour [deg] (compass
 * degrees) at the departure point, adding [penaltySec] seconds whenever the
 * route disobeys it. The penalty is larger the faster the rider is going, so a
 * fresh line never opens with a U-turn on a fast road.
 */
data class HeadingHint(val deg: Double, val penaltySec: Int)

/**
 * [hint] as GraphHopper `heading` query params, or empty when there is none.
 * Needs flexible routing, so a caller adding this must also disable CH.
 */
internal fun headingQuery(hint: HeadingHint?): String =
    if (hint == null) ""
    else "&heading=${headingDegInt(hint.deg)}&heading_penalty=${hint.penaltySec}"

/** [deg] wrapped into GraphHopper's [0, 360) integer degrees. */
internal fun headingDegInt(deg: Double): Int = ((deg % 360.0 + 360.0) % 360.0).toInt()

/**
 * The GET for a loop with no custom model. `ch.disable` is not optional:
 * GraphHopper rejects `algorithm=round_trip` on a CH profile with a 400, and
 * the repo's GraphHopper config prepares CH for `moto` (#626).
 */
internal fun roundTripQuery(
    base: String,
    start: LatLon,
    distanceMeters: Double,
    seed: Long,
    headingDeg: Double?,
): String =
    base +
        "/route?profile=moto" +
        "&point=${start.lat},${start.lon}" +
        "&algorithm=round_trip" +
        "&round_trip.distance=${distanceMeters.toInt()}" +
        "&round_trip.seed=$seed" +
        "&ch.disable=true" +
        (headingDeg?.let { "&heading=${it.toInt()}" } ?: "") +
        "&points_encoded=false&details=max_speed&details=roundabout&details=road_class"

/**
 * The GET [RoutingClient.randomRoadDestination] snaps a random spin target
 * with (#1078), and [RoutingClient.snapStop] a planned-route stop (#1080).
 * GraphHopper snaps to any road class by default, so without
 * `snap_prevention` a point can land on a motorway, up a ramp
 * (`motorway` covers `motorway_link`), or in a tunnel or on a bridge above or
 * below the road meant. Trunks are kept off for moto only, matching
 * [TravelMode]'s Overpass regexes. The GET name is singular: GraphHopper
 * silently ignores `snap_preventions` on a GET.
 */
internal fun snapQuery(base: String, from: LatLon, to: LatLon, profile: String): String =
    base +
        "/route?profile=$profile" +
        "&point=${from.lat},${from.lon}" +
        "&point=${to.lat},${to.lon}" +
        "&points_encoded=false" +
        "&snap_prevention=motorway" +
        (if (profile == TravelMode.MOTO.ghProfile) "&snap_prevention=trunk" else "") +
        "&snap_prevention=tunnel&snap_prevention=bridge&snap_prevention=ferry"

/** The last of a `/route` response's `snapped_waypoints` ([lon, lat] pairs), or null when it has none. */
internal fun lastSnappedWaypoint(body: String): LatLon? {
    val snapped = jsonObjectOf(body).optArray("paths")?.optObject(0)
        ?.optObject("snapped_waypoints")?.optArray("coordinates") ?: return null
    val last = snapped.optArray(snapped.size - 1) ?: return null
    return LatLon(last.optDouble(1), last.optDouble(0))
}

/** One `/route` request: a GET when [body] is null, else a POST of [body]. */
internal data class RouteRequest(val url: String, val body: String?)

/**
 * The request [RoutingClient.routeVia] sends, split out so the body is
 * testable without a MockEngine — the reason [roundTripQuery] is. Any priority
 * rule ([RoutePreferences.rulesFor]) switches to a POST with a custom model,
 * which needs flexible routing — hence `ch.disable`. A [heading] does the
 * same: GraphHopper only honours `heading` outside CH. So does an [avoid]
 * area: it is a custom model, so it always posts, its priority rule last.
 */
internal fun routeViaRequest(
    base: String,
    points: List<LatLon>,
    profile: String,
    preferences: RoutePreferences,
    heading: HeadingHint?,
    avoid: PenaltyArea? = null,
): RouteRequest {
    val rules = preferences.rulesFor(profile)
    if (rules.isEmpty() && avoid == null) {
        val query = buildString {
            append(base)
            append("/route?profile=").append(profile)
            for (p in points) append("&point=${p.lat},${p.lon}")
            append("&points_encoded=false&details=max_speed&details=roundabout&details=road_class")
            if (heading != null) {
                append("&ch.disable=true")
                append(headingQuery(heading))
            }
        }
        return RouteRequest(query, null)
    }
    val body = buildJsonObject {
        put("profile", profile)
        putJsonArray("points") {
            for (p in points) addJsonArray { add(p.lon); add(p.lat) }
        }
        put("points_encoded", false)
        putJsonArray("details") { add("max_speed"); add("roundabout"); add("road_class") }
        put("ch.disable", true)
        if (heading != null) {
            putJsonArray("headings") { add(headingDegInt(heading.deg)) }
            put("heading_penalty", heading.penaltySec)
        }
        putJsonObject("custom_model") {
            if (avoid == null) {
                put("priority", rules)
            } else {
                putJsonArray("priority") {
                    for (rule in rules) add(rule)
                    addJsonObject {
                        put("if", "in_${avoid.id}")
                        put("multiply_by", avoid.multiplyBy)
                    }
                }
                put("areas", penaltyAreaGeoJson(avoid))
            }
        }
    }
    return RouteRequest(base + "/route", body.string())
}

/**
 * A polygon area an A→B route should keep off, as a priority penalty rather
 * than an exclusion: the rider's own street, inside it, has to stay routable.
 * [polygons] are rings of [LatLon] (closed or not; the request closes them),
 * usually [PenaltyCorridor.polygons]. [id] names the area in the custom model
 * (`in_<id>`), so it must be a plain identifier: letters, digits, `_`.
 * [multiplyBy] scales the priority of every road touching the area — GraphHopper
 * matches whole edges, so a side road joining it is penalised along its length.
 */
data class PenaltyArea(val id: String, val polygons: List<List<LatLon>>, val multiplyBy: Double)

/**
 * [area] as the custom model's `areas`: a GeoJSON `FeatureCollection` with one
 * `MultiPolygon` feature, `[lon, lat]` order, every ring closed. One feature
 * rather than a `Polygon` per ring keeps the priority rule a single `in_<id>`;
 * GraphHopper 12 accepts it (checked against CT 122 for #918).
 */
private fun penaltyAreaGeoJson(area: PenaltyArea): JsonObject = buildJsonObject {
    put("type", "FeatureCollection")
    putJsonArray("features") {
        addJsonObject {
            put("type", "Feature")
            put("id", area.id)
            putJsonObject("properties") {}
            putJsonObject("geometry") {
                put("type", "MultiPolygon")
                putJsonArray("coordinates") {
                    for (ring in area.polygons) {
                        if (ring.isEmpty()) continue
                        addJsonArray {
                            addJsonArray {
                                val closed = if (ring.first() == ring.last()) ring else ring + ring.first()
                                for (p in closed) addJsonArray { add(p.lon); add(p.lat) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Snaps a road spin tries for a better pick, and while it has none at all. */
private const val SPIN_TRIES = 4
private const val SPIN_MAX_TRIES = 12

/**
 * Client for a self-hosted GraphHopper instance. Configured by the user in
 * the app; the URL lives only in app-private preferences, never in the
 * repo/APK.
 */
object RoutingClient {

    /** Via points a route carries for the Google Maps handoff, which takes at most 9. */
    private const val GOOGLE_VIAS = 8

    /** `road_class` values a via must stay off ([ViaSampler]); `motorway` covers its ramps. */
    private val FAST_ROAD_CLASSES = setOf("motorway", "trunk")

    /** [routingBase], or a distinguishable error when no routing server is
     *  configured — same shape as [routeVia]'s point-count guard, and what
     *  keeps a blank base from being concatenated into a bare "/route" URL. */
    private fun requireRoutingBase(config: ServerConfig): String =
        routingBase(config).ifBlank { throw NoRoutingServerException() }

    suspend fun roundTrip(
        config: ServerConfig,
        start: LatLon,
        distanceMeters: Double,
        seed: Long,
        headingDeg: Double? = null,
        preferences: RoutePreferences = RoutePreferences(),
    ): RouteResult {
        // Long loops can point past the graph's map edge or into road-sparse
        // areas ("could not find a valid point"). Shrink and reroll direction
        // until routable; the UI reports the real loop length.
        var dist = distanceMeters
        var s = seed
        var lastError: IOException? = null
        repeat(4) {
            try {
                return requestRoundTrip(config, start, dist, s, headingDeg, preferences)
            } catch (e: IOException) {
                lastError = e
                dist *= 0.75
                s = kotlin.random.Random.nextLong()
            }
        }
        throw lastError ?: IOException("Round trip failed")
    }

    private suspend fun requestRoundTrip(
        config: ServerConfig,
        start: LatLon,
        distanceMeters: Double,
        seed: Long,
        headingDeg: Double?,
        preferences: RoutePreferences,
    ): RouteResult {
        // Every option but avoidHighways shapes a loop: a moto round trip never
        // takes a motorway, so that one would only add a custom model for nothing.
        val rules = preferences.copy(avoidHighways = false).priorityRules()
        if (rules.isEmpty()) {
            return fetchRoute(
                roundTripQuery(requireRoutingBase(config), start, distanceMeters, seed, headingDeg),
                trimViaSpurs = true,
            )
        }
        // A loop is where this matters most: left to itself, round_trip strings
        // together whatever is nearby, which around here means farm lanes.
        val body = buildJsonObject {
            put("profile", "moto")
            putJsonArray("points") {
                addJsonArray { add(start.lon); add(start.lat) }
            }
            put("algorithm", "round_trip")
            // Flat hint keys, exactly as in the query string. Nested under a
            // "round_trip" object they are silently ignored and every loop comes
            // back as GraphHopper's 10 km default.
            put("round_trip.distance", distanceMeters.toInt())
            put("round_trip.seed", seed)
            put("points_encoded", false)
            putJsonArray("details") { add("max_speed"); add("roundabout"); add("road_class") }
            put("ch.disable", true)
            putJsonObject("custom_model") {
                put("priority", rules)
            }
            headingDeg?.let { h -> putJsonArray("headings") { add(h.toInt()) } }
        }
        return fetchRoute(requireRoutingBase(config) + "/route", body.string(), trimViaSpurs = true)
    }

    /**
     * Turn-by-turn route between two points, for in-app navigation. Delegates
     * to [routeVia] so there is a single query-building path for the two-point
     * and multi-stop cases.
     *
     * `@Throws(Exception::class)`, same as [routeVia] below: both are called
     * directly from iosApp/Detour, and delegating to `routeVia` doesn't
     * inherit its annotation — each exported entry point needs its own. See
     * the doc on [SyncClient.sync] for why `Exception` and not just
     * `IOException`.
     */
    @Throws(Exception::class)
    suspend fun route(
        config: ServerConfig,
        from: LatLon,
        to: LatLon,
        profile: String,
        preferences: RoutePreferences = RoutePreferences(),
        /** Set by a reroute so the fresh line continues in the rider's
         *  direction of travel instead of turning them around; see [HeadingHint]. */
        heading: HeadingHint? = null,
    ): RouteResult = routeVia(
        config, listOf(from, to), profile, preferences, heading,
    )

    /**
     * Turn-by-turn route through an ordered list of stops (a saved multi-point
     * route, or the plain two-point case via [route]). What it sends is
     * [routeViaRequest].
     */
    @Throws(Exception::class)
    suspend fun routeVia(
        config: ServerConfig,
        points: List<LatLon>,
        profile: String,
        preferences: RoutePreferences = RoutePreferences(),
        heading: HeadingHint? = null,
    ): RouteResult {
        if (points.size < 2) throw IOException("routeVia needs at least two points")
        val request = routeViaRequest(requireRoutingBase(config), points, profile, preferences, heading)
        return fetchRoute(request.url, request.body)
    }

    /**
     * A route from [from] to [to] that keeps off [avoid] where it can — the
     * return leg of a turnaround loop (#889), penalising the way out. A new
     * entry point rather than a parameter on [route]: Swift calls [route] and
     * [routeVia] with every argument and the ObjC export has no defaults.
     */
    @Throws(Exception::class)
    suspend fun routeAvoiding(
        config: ServerConfig,
        from: LatLon,
        to: LatLon,
        profile: String,
        preferences: RoutePreferences,
        avoid: PenaltyArea,
    ): RouteResult {
        val request = routeViaRequest(
            requireRoutingBase(config), listOf(from, to), profile, preferences, heading = null, avoid = avoid,
        )
        return fetchRoute(request.url, request.body)
    }

    /**
     * [routeVia] with what its curvy preset cost (#635): the route as asked,
     * plus [DetourCost] against the fastest route with the same avoid options
     * and [Curviness.forecastScore]. The fastest route is a second request,
     * made alongside the first and only when a preset is actually in effect —
     * a car profile, [CurvyPreset.FAST], or a preset the caller's preferences
     * didn't keep has nothing to compare against.
     *
     * A fastest route that fails leaves [CurvyRoute.detourCost] null rather
     * than failing a route the rider can still ride.
     */
    @Throws(Exception::class)
    suspend fun curvyRouteVia(
        config: ServerConfig,
        points: List<LatLon>,
        profile: String,
        preferences: RoutePreferences = RoutePreferences(),
        heading: HeadingHint? = null,
    ): CurvyRoute = coroutineScope {
        val compare = preferences.curvy != CurvyPreset.FAST && profile == TravelMode.MOTO.ghProfile
        val fastest = if (!compare) null else async {
            try {
                routeVia(config, points, profile, preferences.copy(curvy = CurvyPreset.FAST), heading)
            } catch (e: IOException) {
                null
            }
        }
        val route = routeVia(config, points, profile, preferences, heading)
        CurvyRoute(
            route = route,
            detourCost = fastest?.await()?.let { DetourCost.between(route, it) },
            curviness = Curviness.forecastScore(route),
        )
    }

    private suspend fun fetchRoute(
        url: String,
        postBody: String? = null,
        trimViaSpurs: Boolean = false,
    ): RouteResult {
        val text = try {
            Http.request(
                method = if (postBody != null) "POST" else "GET",
                url = url,
                body = postBody,
                headers = RoutingServer.userAgentHeaders(),
                readTimeoutMs = 20_000,
            )
        } catch (e: HttpStatusException) {
            val message = "Routing server error: HTTP ${e.code}"
            // GraphHopper answers "no path" and "point not on the map" with a 400.
            throw when {
                e.code != 400 -> HttpStatusException(e.code, e.body, message)
                saysOutsideMap(e.body) -> OutsideMapException(message)
                else -> NoRouteException(message)
            }
        }
        return parseRoute(text, trimViaSpurs)
    }

    /** One GraphHopper instruction; its roundabout exit angle is measured later, on the final polyline. */
    private fun parseInstruction(ins: JsonObject): NavInstruction {
        val interval = ins.optArray("interval") ?: JsonArrayEmpty
        return NavInstruction(
            text = ins.optString("text"),
            distanceMeters = ins.optDouble("distance", 0.0),
            sign = ins.optInt("sign"),
            startIndex = interval.optInt(0),
            endIndex = interval.optInt(1),
            // Only present on roundabout instructions, and negative when
            // GraphHopper can't tell which exit; 0 means "don't show one".
            exitNumber = ins.optInt("exit_number").coerceAtLeast(0),
            timeMs = if (ins.has("time")) ins.optLong("time").coerceAtLeast(0L) else null,
        )
    }

    /** [ins] with its exit angle measured on [line], when it is a roundabout. */
    private fun withRoundaboutTurn(ins: NavInstruction, line: List<LatLon>, ringSpans: List<IntRange>): NavInstruction {
        if (ins.sign != 6 && ins.sign != -6) return ins
        val exitIndex = ringSpans.firstOrNull { ins.startIndex in it.first until it.last }?.last ?: ins.endIndex
        return ins.copy(roundaboutTurnDeg = roundaboutTurnDeg(line, ins.startIndex, exitIndex))
    }

    /** The `max_speed` path detail, its spans read through [cut]. */
    private fun speedLimits(path: JsonObject, cut: LoopSpurs.Cut): List<SpeedLimitSegment> =
        path.optObject("details")?.optArray("max_speed")?.arrays().orEmpty()
            .mapNotNull { seg ->
                cut.range(seg.optInt(0)..seg.optInt(1))?.let { r ->
                    SpeedLimitSegment(
                        fromIndex = r.first,
                        toIndex = r.last,
                        kmh = if (seg.isNull(2)) null else seg.optDouble(2),
                    )
                }
            }

    /**
     * [trimViaSpurs] cuts the out-and-back spurs `round_trip` leaves at its own
     * vias ([LoopSpurs], #1219) — only for a round trip, where every via is the
     * router's; a via the rider chose is somewhere they mean to go.
     *
     * Public, not `internal`, so the app's drive simulator can ride a recorded
     * response (testdata/nav/golden/, docs/NAVIGATION_TEST_BENCH.md T1) through
     * the same parse a live route takes; it reads nothing but [text].
     */
    fun parseRoute(text: String, trimViaSpurs: Boolean = false): RouteResult {
        val path = jsonObjectOf(text).optArray("paths")?.optObject(0)
            ?: throw NoRouteException("Routing server returned no route")
        val coords = path.optObject("points")?.optArray("coordinates") ?: JsonArrayEmpty
        val rawLine = ArrayList<LatLon>(coords.size)
        for (c in coords.arrays()) { // GeoJSON order: [lon, lat]
            rawLine.add(LatLon(c.optDouble(1), c.optDouble(0)))
        }
        if (rawLine.size < 2) throw NoRouteException("Routing server returned an empty route")

        val rawInstructions = path.optArray("instructions")?.objects().orEmpty().map(::parseInstruction)
        // Everything below reads indices through `cut`, so the polyline,
        // instructions and detail spans stay in step when a spur is trimmed.
        val cut = if (trimViaSpurs) LoopSpurs.find(rawLine, rawInstructions) else LoopSpurs.Cut.NONE
        val polyline = cut.line(rawLine)
        val trimmed = cut.instructions(rawLine, rawInstructions)

        // `[from, to]` spans of the polyline that run on a roundabout, from the
        // `roundabout` path detail. A roundabout instruction's own `interval`
        // ends at the *next* maneuver — which can be a kilometre past the exit —
        // so its `endIndex` is no use for measuring the exit direction; the
        // detail's `to` is the point where the route actually leaves the ring.
        val roundaboutSpans = path.optObject("details")?.optArray("roundabout")?.arrays().orEmpty()
            .mapNotNull { seg -> if (seg.optBoolean(2)) cut.range(seg.optInt(0)..seg.optInt(1)) else null }

        val instructions = trimmed.map { withRoundaboutTurn(it, polyline, roundaboutSpans) }

        val speedLimits = speedLimits(path, cut)

        // Motorway (which covers its `_link` ramps) and trunk spans: a via
        // there can snap to the other carriageway in Google Maps (#1079).
        val fastRoadSpans = path.optObject("details")?.optArray("road_class")?.arrays().orEmpty()
            .mapNotNull { seg ->
                if (seg.optString(2) in FAST_ROAD_CLASSES) cut.range(seg.optInt(0)..seg.optInt(1)) else null
            }

        // A trimmed spur takes its instructions' road and riding time with it.
        val cutMeters = rawInstructions.sumOf { it.distanceMeters } - instructions.sumOf { it.distanceMeters }
        val cutMs = rawInstructions.sumOf { it.timeMs ?: 0L } - instructions.sumOf { it.timeMs ?: 0L }
        return RouteResult(
            polyline = polyline,
            waypoints = ViaSampler.sample(
                polyline,
                GOOGLE_VIAS,
                turnIndices = instructions.map { it.startIndex },
                avoidSpans = fastRoadSpans,
            ),
            distanceMeters = path.optDouble("distance").takeIf { !it.isNaN() }?.let { it - cutMeters },
            instructions = instructions,
            timeMs = path.optLong("time").takeIf { it > 0 }?.let { it - cutMs },
            speedLimits = speedLimits,
        )
    }

    /**
     * Random road destination via the server: pick a random coordinate in the
     * circle and let GraphHopper snap it to the nearest routable road. Retries
     * a few times if the snap lands far outside the circle (water, forests).
     * With [explored] set, undiscovered spots are strongly preferred; an
     * explored result is only used when every attempt landed on known roads.
     *
     * With no road at all after [SPIN_TRIES] it goes on to [SPIN_MAX_TRIES]:
     * on the coast half the points are sea, and four of those in a row is one
     * spin in twelve.
     */
    suspend fun randomRoadDestination(
        config: ServerConfig,
        center: LatLon,
        radiusMeters: Double,
        bearingDeg: Double? = null,
        explored: ExploredArea? = null,
        profile: String = "moto",
        minRadiusMeters: Double = 0.0,
    ): LatLon {
        var best: LatLon? = null
        var exploredHit: LatLon? = null
        repeat(SPIN_MAX_TRIES) { attempt ->
            // Settle for what there is after a few tries; with nothing at all, keep going.
            if (attempt >= SPIN_TRIES) (exploredHit ?: best)?.let { return it }
            val target = generateSequence {
                RoadRoulette.randomPointInCircle(center, radiusMeters, bearingDeg, minRadiusMeters)
            }.take(6).firstOrNull { explored?.isExplored(it) != true }
                ?: RoadRoulette.randomPointInCircle(center, radiusMeters, bearingDeg, minRadiusMeters)
            val snapped = snapToRoad(config, center, target, profile) ?: return@repeat
            val dist = RoadRoulette.distanceMeters(center, snapped)
            if (dist < minRadiusMeters) return@repeat // too close, discard entirely
            if (dist <= radiusMeters * 1.15) {
                if (explored?.isExplored(snapped) != true) return snapped
                if (exploredHit == null) exploredHit = snapped
            } else {
                best = snapped
            }
        }
        return exploredHit ?: best
            ?: throw NoRouteException("Routing server could not find a road")
    }

    private suspend fun snapToRoad(
        config: ServerConfig,
        from: LatLon,
        to: LatLon,
        profile: String,
    ): LatLon? {
        val url = snapQuery(requireRoutingBase(config), from, to, profile)
        val body = try {
            Http.get(url, RoutingServer.userAgentHeaders(), readTimeoutMs = 15_000)
        } catch (e: HttpStatusException) {
            // Every target fails from a start off the map, so say that instead.
            if (e.code == 400 && saysStartOutsideMap(e.body)) {
                throw OutsideMapException("Routing server error: HTTP ${e.code}")
            }
            return null // unroutable target: caller retries
        }
        return lastSnappedWaypoint(body)
    }

    /**
     * Snap a planned-route stop once, when it is placed (#1080), off the
     * road classes [snapQuery] keeps it off. A bare point routed through
     * [routeVia] snaps to the nearest edge of any class, so a stop beside a
     * bridge or tunnel could land on the road above or below and send the
     * route to the next exit and back. Returns [at] unchanged when the snap
     * cannot be had — no routing server, an HTTP or network error, a body
     * without a snapped point — so placing a stop never fails.
     */
    suspend fun snapStop(config: ServerConfig, at: LatLon, profile: String): LatLon =
        try {
            snapToRoad(config, at, at, profile) ?: at
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            at
        }
}

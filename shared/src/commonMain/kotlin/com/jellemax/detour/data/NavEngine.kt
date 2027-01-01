package com.jellemax.detour.data

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Route-following math for in-app navigation. Pure functions, no state. */
object NavEngine {

    /** How many segments ahead [advance] looks. Sixteen covers a second of
     *  motorway at any vertex spacing the routers produce, and closes a
     *  background-sized gap in a handful of frames. Public because it is also
     *  how far a tie on a road ridden twice can jump the snap onto the other
     *  leg, which the app's heading check has to look past (#1009). */
    const val ADVANCE_SEGMENTS = 16

    /** How much nearer a later segment has to be before [advance] takes it
     *  over an earlier one. Where a route rides the same road out and back,
     *  the router hands both legs the same vertices, so a rider on the
     *  outbound leg is as near the return leg as to their own, and floating
     *  point picked the winner: it picked the return leg hundreds of metres
     *  before the turnaround (#1084). Half a metre is far above that noise.
     *  It costs lag past a vertex: half a metre for a fix on the line, and
     *  for one `o` m off it about √o m (~3 m at 10 m off, ~4.5 m at 20 m).
     *  Only in a window: a full search takes the nearest, as a reseed must. */
    private const val LATER_LEG_MARGIN_METERS = 0.5

    /** How much further along than twice its distance back [advance] may
     *  move a fix that sits behind its start. [advance] can't snap behind
     *  where it started, so such a fix scores worse on its own road than on
     *  a return leg riding the same tarmac, and the snap would jump across
     *  the turnaround on a metre of jitter (#1084). A real U-turn close to
     *  the turnaround moves about twice the distance ridden back, plus the
     *  bit still short of it; this covers the bit. */
    private const val TURNAROUND_SLACK_METERS = 10.0

    /** A turn sharper than this, in degrees, is a turnaround to [advance],
     *  which keeps the earlier leg on a tie there; a gentler one is a corner,
     *  past which the road after it takes over (#1068). */
    private const val TURNAROUND_DEG = 135.0

    /** How far behind where it started a fix has to be before [advance]
     *  takes it as a U-turn rather than holding it (#1084). Above standstill
     *  jitter and a predicted marker's overshoot, which are a few metres;
     *  well under the 60 m off-route escape in `ViaStops.follow` and the
     *  marker loop's unsnap, so an early U-turn reaches the return leg
     *  before either fires. */
    private const val U_TURN_BACK_METERS = 20.0

    /** [NavEngine.cut]'s two halves of a route: the road behind you and the
     *  road ahead, sharing only the point they meet at. */
    data class Cut(val behind: List<LatLon>, val ahead: List<LatLon>)

    data class Progress(
        /** Distance from the current position to the nearest point on the route. */
        val offRouteMeters: Double,
        /** The position snapped onto the route: the point [offRouteMeters] was
         *  measured to. Nothing draws it today — the phone's marker rides
         *  [Along.at], which is the windowed snap — so this is the per-fix
         *  answer, for a consumer that has a Progress and no frame loop. */
        val snappedAt: LatLon,
        /**
         * Compass bearing of the route segment [snappedAt] landed on, degrees
         * from north; null when that segment has zero length, because a router
         * may repeat a point and a heading-up camera must not read that as
         * north.
         *
         * The snap behind it is a *global* nearest-point search, so where a
         * route rides the same tarmac twice this can name the other leg and be
         * 180 degrees out. [advance] is the windowed, forward-only answer, and
         * is what the phone's camera and marker follow; anything driving a
         * rotation off this one wants that instead.
         */
        val segmentBearingDeg: Double?,
        /** The upcoming maneuver (arrival instruction near the end). */
        val nextInstruction: NavInstruction?,
        val distanceToTurnMeters: Double,
        val remainingMeters: Double,
        /**
         * Full route length, measured along the polyline rather than taken from
         * the router's reported distance, so it is always present and always
         * consistent with [remainingMeters]. An external display needs both to
         * draw progress along the route.
         */
        val routeMeters: Double,
        val remainingTimeMs: Long?,
        /** Posted speed limit on the road segment closest to the current position. */
        val speedLimitKmh: Double?,
        /** The maneuver after [nextInstruction], for the "then…" pill under the
         *  banner; null past the last turn or when there's only one left. */
        val nextNextInstruction: NavInstruction? = null,
        /** Distance from the current position to [nextNextInstruction], same
         *  basis as [distanceToTurnMeters]. */
        val distanceToNextNextMeters: Double? = null,
    ) {
        /** How much of the route is behind you, 0..1 — [remainingMeters] read
         *  the other way round. A fraction rather than metres because the map
         *  that draws it measures the same polyline with its own arithmetic:
         *  ratios agree between the two where absolute distances need not. */
        val drivenFraction: Double
            get() = if (routeMeters > 0.0)
                ((routeMeters - remainingMeters) / routeMeters).coerceIn(0.0, 1.0)
            else 0.0
    }

    /** Where [pos] is along [route]: snap to the nearest segment, then derive
     *  the upcoming instruction and remaining distance/time. */
    fun progress(route: RouteResult, pos: LatLon): Progress? {
        val line = route.polyline
        if (line.size < 2) return null

        // Local equirectangular projection around pos; fine at route scale.
        val mPerLat = 111_320.0
        val mPerLon = 111_320.0 * cos(pos.lat * PI / 180.0)
        fun x(p: LatLon) = (p.lon - pos.lon) * mPerLon
        fun y(p: LatLon) = (p.lat - pos.lat) * mPerLat

        // One pass: nearest segment plus cumulative distance to each vertex.
        val cumAt = DoubleArray(line.size)
        var bestDist = Double.MAX_VALUE
        var bestIndex = 0
        var bestAlong = 0.0
        var bestT = 0.0
        for (i in 0 until line.size - 1) {
            val ax = x(line[i]); val ay = y(line[i])
            val bx = x(line[i + 1]); val by = y(line[i + 1])
            val dx = bx - ax; val dy = by - ay
            val segLen2 = dx * dx + dy * dy
            val segLen = sqrt(segLen2)
            // Project pos (the local origin) onto segment A→B, clamped.
            val t = if (segLen2 == 0.0) 0.0
                else max(0.0, min(1.0, -(ax * dx + ay * dy) / segLen2))
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < bestDist) {
                bestDist = d
                bestIndex = i
                bestAlong = cumAt[i] + t * segLen
                bestT = t
            }
            cumAt[i + 1] = cumAt[i] + segLen
        }
        return progressAt(
            route, cumAt, bestIndex, bestAlong,
            snappedAt = interpolate(line[bestIndex], line[bestIndex + 1], bestT),
            offRouteMeters = bestDist,
        )
    }

    /**
     * [progress] for a rider [along] places on the line — [advance]'s
     * forward-only snap — instead of the globally nearest point.
     *
     * Where a line rides the same road twice (home → store → home through a
     * planned stop, #736) the global snap ties to the outbound leg on the way
     * back: remaining distance stops falling, the next maneuver is one already
     * taken, and the trip never arrives. A caller that follows the rider
     * forward along such a line asks this instead.
     *
     * [offRouteMeters] is the caller's, since [along] keeps its last snap
     * while the rider is off the line and so cannot say how far off they are.
     * Distances along are [lengthMeters]' arithmetic, as [along]'s are.
     */
    fun progressAlong(route: RouteResult, along: Along, offRouteMeters: Double): Progress? {
        val line = route.polyline
        if (line.size < 2) return null
        val cumAt = DoubleArray(line.size)
        for (i in 0 until line.size - 1) cumAt[i + 1] = cumAt[i] + segmentMeters(line[i], line[i + 1])
        return progressAt(
            route, cumAt, along.index.coerceIn(0, line.size - 2), along.meters,
            snappedAt = along.at,
            offRouteMeters = offRouteMeters,
        )
    }

    /** The [Progress] of a rider [alongMeters] along [route], on the segment
     *  from vertex [index]; [cumAt] is the distance along to every vertex. */
    private fun progressAt(
        route: RouteResult,
        cumAt: DoubleArray,
        index: Int,
        alongMeters: Double,
        snappedAt: LatLon,
        offRouteMeters: Double,
    ): Progress {
        val line = route.polyline
        val total = cumAt.last()
        val remaining = max(0.0, total - alongMeters)

        val next = route.instructions.firstOrNull { it.startIndex > index }
            ?: route.instructions.lastOrNull()
        val distToTurn = next
            ?.let { max(0.0, cumAt[it.startIndex.coerceIn(0, line.size - 1)] - alongMeters) }
            ?: remaining
        val nextNext = next?.let { route.instructions.getOrNull(route.instructions.indexOf(it) + 1) }
        val distToNextNext = nextNext
            ?.let { max(0.0, cumAt[it.startIndex.coerceIn(0, line.size - 1)] - alongMeters) }

        return Progress(
            offRouteMeters = offRouteMeters,
            snappedAt = snappedAt,
            segmentBearingDeg = segmentBearing(line, index),
            nextInstruction = next,
            distanceToTurnMeters = distToTurn,
            remainingMeters = remaining,
            routeMeters = total,
            remainingTimeMs = remainingTimeMs(route, cumAt, alongMeters)
                ?: route.timeMs?.let {
                    if (total > 0) (it * remaining / total).toLong() else null
                },
            speedLimitKmh = route.speedLimits
                .firstOrNull { index >= it.fromIndex && index < it.toIndex }
                ?.kmh,
            nextNextInstruction = nextNext,
            distanceToNextNextMeters = distToNextNext,
        )
    }

    /**
     * Time left from [alongMeters] to the end of [route], built from each
     * instruction's own [NavInstruction.timeMs]: the share of an instruction's
     * time still ahead is the share of its stretch still ahead, by distance,
     * and instructions wholly behind count nothing. A town-then-motorway route
     * then shows the motorway's time once the town is done, where the route's
     * average speed spread over its length would not (#1013).
     *
     * Null when there are no instructions or any lacks a time, for the caller
     * to fall back on the route's total.
     */
    private fun remainingTimeMs(route: RouteResult, cumAt: DoubleArray, alongMeters: Double): Long? {
        if (route.instructions.isEmpty()) return null
        val last = cumAt.size - 1
        var ms = 0.0
        for (ins in route.instructions) {
            val time = ins.timeMs ?: return null
            val start = cumAt[ins.startIndex.coerceIn(0, last)]
            val end = cumAt[ins.endIndex.coerceIn(0, last)]
            val span = end - start
            ms += when {
                alongMeters <= start -> time.toDouble()
                alongMeters >= end || span <= 0.0 -> 0.0
                else -> time * (end - alongMeters) / span
            }
        }
        return ms.toLong()
    }

    /** Length of [line] in metres, measured along it with the same flat-earth
     *  approximation [progress] uses. */
    fun lengthMeters(line: List<LatLon>): Double {
        var total = 0.0
        for (i in 0 until line.size - 1) total += segmentMeters(line[i], line[i + 1])
        return total
    }

    /**
     * [line] cut in two at [fraction] (0..1) of its length: the part already
     * driven and the part still ahead, meeting at exactly one point and
     * sharing nothing else.
     *
     * Disjoint on purpose. A map that draws the road behind you differently
     * has to be given two geometries, not one geometry twice: paint a copy of
     * the first N metres over the whole route and every stretch the route
     * rides twice — a round trip's outbound leg, an out-and-back, a
     * self-crossing — comes out dimmed in both directions, telling the rider
     * the road in front of them is done.
     *
     * The cut lands *inside* a segment rather than at the nearest vertex: on a
     * motorway the router can leave kilometres between two points, and a line
     * that only advances when one is passed reads as a stuck map. Either half
     * is empty rather than a single point when there is nothing to draw — a
     * one-point LineString is not a line.
     */
    fun cut(line: List<LatLon>, fraction: Double): Cut {
        if (line.size < 2) return Cut(emptyList(), emptyList())
        val target = lengthMeters(line) * fraction.coerceIn(0.0, 1.0)
        if (target <= 0.0) return Cut(emptyList(), line)
        val behind = ArrayList<LatLon>(line.size)
        behind.add(line[0])
        var walked = 0.0
        for (i in 0 until line.size - 1) {
            val segment = segmentMeters(line[i], line[i + 1])
            if (walked + segment >= target) {
                val t = if (segment <= 0.0) 0.0 else (target - walked) / segment
                val at = interpolate(line[i], line[i + 1], t)
                behind.add(at)
                // Skip the vertex the cut landed on when it landed *on* one, or
                // the ahead line starts with the same point twice.
                return Cut(behind, aheadOf(line, at, if (t >= 1.0) i + 2 else i + 1))
            }
            walked += segment
            behind.add(line[i + 1])
        }
        // Rounding only: the loop above returns for every fraction under 1.
        return Cut(behind, emptyList())
    }

    /** [cut]'s far half: the cut point [at] opens it, then [line] from index
     *  [next] on. Empty when a cut at the very last vertex leaves only [at],
     *  which is not a line at all. */
    private fun aheadOf(line: List<LatLon>, at: LatLon, next: Int): List<LatLon> {
        if (next >= line.size) return emptyList()
        val ahead = ArrayList<LatLon>(line.size - next + 1)
        ahead.add(at)
        for (j in next until line.size) ahead.add(line[j])
        return ahead
    }

    /** The part of [line] behind you at [fraction] — [cut]'s near half. */
    fun prefix(line: List<LatLon>, fraction: Double): List<LatLon> = cut(line, fraction).behind

    /**
     * Where a position sits along a route: the segment it snapped to, the
     * snapped point itself, and how far along the line that is. [lineMeters]
     * rides along so [fraction] needs no second walk of the line.
     *
     * Distances are [lengthMeters]' arithmetic, so [fraction] and [cut] agree
     * about where the same point is.
     */
    data class Along(
        /** [at] lies between `line[index]` and `line[index + 1]`. */
        val index: Int,
        val at: LatLon,
        val meters: Double,
        val lineMeters: Double,
        /** Compass bearing of that segment, degrees from north; null on a
         *  zero-length one. The road's own direction, which is what a
         *  heading-up camera and the marker's nose both want: it does not
         *  twitch with GPS noise on a straight, and it turns with the road at
         *  a junction instead of lagging it by the fix's own smoothing. */
        val bearingDeg: Double?,
        /**
         * Distance along the line to `line[index]` — the vertex, not [at].
         *
         * Carried rather than recovered. [advance] needs this to open its
         * window, and subtracting `segmentMeters(line[index], at)` back off
         * [meters] does not return it: [segmentMeters] takes the cosine of its
         * own midpoint latitude, so the part-segment and the whole segment are
         * scaled by different numbers and the difference does not cancel. It is
         * one-signed, and a frame loop re-derives it sixty times a second — at
         * 30 m/s over 20 km of 500 m vertex spacing it walks the seam 56 m
         * ahead of the rider, dimming road not yet ridden.
         */
        val indexMeters: Double = 0.0,
        /**
         * How far [pos] was from [at] — the windowed snap's own off-route
         * distance, measured to the segment it chose.
         *
         * Not [Progress.offRouteMeters]. That one measures to the globally
         * nearest point on the whole route, so on an out-and-back it can be a
         * few metres from the *other* leg while the rider is hundreds of metres
         * from the one they are actually on. Anything deciding whether to draw
         * this snap has to ask this field, or it will park the marker on a leg
         * the rider left half an hour ago.
         *
         * Defaults to [Double.MAX_VALUE]: an `Along` nobody measured is as far
         * off the line as it gets, so a caller that forgets falls back to the
         * raw fix rather than silently snapping.
         */
        val offRouteMeters: Double = Double.MAX_VALUE,
        /**
         * The window ran out before [pos] did: [at] is the far end of the
         * segments [advance] searched, not the nearest point to the rider.
         * The marker loop hands `null` back as the next `from`, so the frame
         * after searches the whole line once — one global search, rather than
         * one recut of two route-sized GeoJSON sources per window of gap.
         */
        val beyondWindow: Boolean = false,
    ) {
        /** [meters] as a share of the whole line, 0..1. */
        val fraction: Double
            get() = if (lineMeters > 0.0) (meters / lineMeters).coerceIn(0.0, 1.0) else 0.0
    }

    /**
     * Re-snap [pos] onto [line], continuing from [from].
     *
     * Given a [from], only the [ADVANCE_SEGMENTS] segments starting at the one
     * it sat on are searched, which is what makes this affordable once per
     * displayed frame and is also what keeps it honest: a global nearest-point
     * search run at frame rate strobes between legs wherever a route rides the
     * same tarmac twice, because both legs are equally near. A forward window
     * cannot go backwards past where it started. It can still reach
     * past a turnaround onto the return leg, so of equally near segments the
     * earliest wins ([LATER_LEG_MARGIN_METERS]), and a fix behind where it
     * started only crosses to the return leg once it is far enough back to
     * have turned ([U_TURN_BACK_METERS], [TURNAROUND_SLACK_METERS]).
     *
     * When [pos] is beyond the window — the app was in the background, or a fix
     * jumped — the snap clamps to the far end of the window and says so in
     * [Along.beyondWindow]. A caller that carries on from the clamp closes the
     * gap a window a frame; the marker loop drops it instead and pays one full
     * search on the next frame. Pass a null [from] to search the whole line,
     * which is what seeds the first frame of a drive.
     */
    fun advance(line: List<LatLon>, pos: LatLon, from: Along?): Along {
        if (line.size < 2) return Along(
            index = 0, at = pos, meters = 0.0, lineMeters = 0.0, bearingDeg = null)
        val windowed = from != null && from.index < line.size - 1
        val first = if (windowed) from!!.index else 0
        val last = if (windowed) min(line.size - 1, first + ADVANCE_SEGMENTS) else line.size - 1
        // How far along the line the vertex the window opens on is.
        var cum = if (windowed) from!!.indexMeters else 0.0
        val total = if (windowed) from!!.lineMeters else lengthMeters(line)

        // Local equirectangular projection around pos, the same one [progress]
        // snaps with; the distances *along* stay [segmentMeters]'.
        val mPerLat = 111_320.0
        val mPerLon = 111_320.0 * cos(pos.lat * PI / 180.0)
        var bestDist = Double.MAX_VALUE
        var bestT = 0.0
        // What a window of only zero-length segments, which the loop skips,
        // answers: the vertex they all sit on, and how far the fix is from it.
        val offFirst = hypot((line[first].lon - pos.lon) * mPerLon, (line[first].lat - pos.lat) * mPerLat)
        var best = Along(first, line[first], cum, total, segmentBearing(line, first), cum, offFirst)
        // Not behind [from] on the segment it sat on, either: just past a
        // turnaround the rider is as near the leg they rode in on as the one
        // they are riding out on, and only going forward tells them apart.
        // Applies to the window's first segment only.
        var tFrom = startT(line, from.takeIf { windowed })
        // Windowed only. A full search is a reseed, and nothing says the
        // rider is on the earlier leg: with the margin it would always seed
        // the outbound leg of an out-and-back, and a rider on the way back
        // would be pinned there, facing the wrong way, by the window.
        val margin = laterLegMargin(windowed)
        for (i in first until last) {
            val ax = (line[i].lon - pos.lon) * mPerLon
            val ay = (line[i].lat - pos.lat) * mPerLat
            val dx = (line[i + 1].lon - pos.lon) * mPerLon - ax
            val dy = (line[i + 1].lat - pos.lat) * mPerLat - ay
            val segLen2 = dx * dx + dy * dy
            val segment = segmentMeters(line[i], line[i + 1])
            // A repeated point (GPX imports have them) is no road: it has no
            // bearing to snap to, and its one point is its neighbours' ends.
            // Its t is 0/0, so it is skipped before d is read.
            val t = max(tFrom, min(1.0, -(ax * dx + ay * dy) / segLen2))
            val d = hypot(ax + t * dx, ay + t * dy)
            // Earliest wins a tie ([LATER_LEG_MARGIN_METERS]), but not past a corner.
            if (segLen2 > 0.0 && takesOver(line, i, d, bestDist - margin, best, bestT)) {
                bestDist = d
                bestT = t
                best = Along(
                    index = i,
                    at = interpolate(line[i], line[i + 1], t),
                    meters = (cum + t * segment).coerceIn(0.0, total),
                    lineMeters = total,
                    bearingDeg = segmentBearing(line, i),
                    indexMeters = cum,
                    offRouteMeters = d,
                )
            }
            cum += segment
            tFrom = 0.0
        }
        // A fix behind [from] that only lost its own segment because the snap
        // can't go back: a later segment it is no nearer to than that one,
        // a turnaround away, is the same tarmac the other way. Taken only
        // once the rider has come back far enough to have turned.
        // (The held snap is at [from]'s own index, so the clamp test below
        // never reads the stale bestT for it.)
        best = heldAtTurnaround(line, pos, from.takeIf { windowed }, best, bestDist)
        // The far end of a window that stops short of the line's end is a
        // clamp, not a snap: the rider is further along than it could see. A
        // window that reaches the end clamps there because the rider is past
        // the destination, which a full search would only confirm.
        if (windowed && last < line.size - 1 && best.index == last - 1 && bestT >= 1.0) {
            best = best.copy(beyondWindow = true)
        }
        return best
    }

    /**
     * [from] held, with [pos]'s distance to it, when [best], on a later
     * segment, beat the road the rider is on only because [advance] can't
     * go back along it: [pos] is less than [U_TURN_BACK_METERS] behind [from]
     * on the road leading up to it, no further from that road than [bestDist]
     * (within [LATER_LEG_MARGIN_METERS]), and [best] is further along than
     * twice that distance back plus [TURNAROUND_SLACK_METERS]. That is the
     * return leg of an out-and-back seen from jitter, not a rider who turned.
     * [best] otherwise.
     */
    private fun heldAtTurnaround(line: List<LatLon>, pos: LatLon, from: Along?, best: Along, bestDist: Double): Along {
        if (from == null || best.index == from.index) return best
        val back = behindOnRoad(line, pos, from)
        val held = back.first < U_TURN_BACK_METERS &&
            back.second <= bestDist + LATER_LEG_MARGIN_METERS &&
            best.meters - from.meters > 2.0 * back.first + TURNAROUND_SLACK_METERS
        if (!held) return best
        val mPerLon = 111_320.0 * cos(pos.lat * PI / 180.0)
        val off = hypot((from.at.lon - pos.lon) * mPerLon, (from.at.lat - pos.lat) * 111_320.0)
        return from.copy(offRouteMeters = off, beyondWindow = false)
    }

    /**
     * [pos] snapped onto the road up to [from], from [from] back to
     * [U_TURN_BACK_METERS] behind it (the segment reaching past that whole):
     * how far behind [from] the snap is, and how far [pos] is from it.
     */
    private fun behindOnRoad(line: List<LatLon>, pos: LatLon, from: Along): Pair<Double, Double> {
        val mPerLon = 111_320.0 * cos(pos.lat * PI / 180.0)
        var behind = 0.0
        var dist = Double.MAX_VALUE
        var i = from.index
        var segStart = from.indexMeters
        var tEnd = startT(line, from)
        while (i >= 0 && from.meters - segStart - tEnd * segmentMeters(line[i], line[i + 1]) < U_TURN_BACK_METERS) {
            val segment = segmentMeters(line[i], line[i + 1])
            val ax = (line[i].lon - pos.lon) * mPerLon
            val ay = (line[i].lat - pos.lat) * 111_320.0
            val dx = (line[i + 1].lon - pos.lon) * mPerLon - ax
            val dy = (line[i + 1].lat - pos.lat) * 111_320.0 - ay
            val segLen2 = dx * dx + dy * dy
            val t = if (segLen2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / segLen2).coerceIn(0.0, tEnd)
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < dist) {
                dist = d
                behind = from.meters - (segStart + t * segment)
            }
            i--
            if (i >= 0) segStart -= segmentMeters(line[i], line[i + 1])
            tEnd = 1.0
        }
        return behind to dist
    }

    /** Whether segment [i], [d] from the fix, beats [best]: nearer than
     *  [bar], or [pastCorner]. */
    private fun takesOver(line: List<LatLon>, i: Int, d: Double, bar: Double, best: Along, bestT: Double): Boolean =
        d < bar || pastCorner(line, i, best, bestT)

    /**
     * Whether segment [i] takes over from [best], snapped [bestT] of the way
     * along its own segment, whatever the margin: [best] is at the end of the
     * segment just before, or before only repeated points, at a corner and
     * not a turnaround ([turnsBack]).
     * Segment [i]'s nearest point is then that same vertex or past it, never
     * further, so the rider is past the corner and on it. Held back by the
     * margin, a rider who rode straight on kept the bearing of the road
     * before, and the heading check never saw them leave (#1068).
     */
    private fun pastCorner(line: List<LatLon>, i: Int, best: Along, bestT: Double): Boolean =
        i > best.index && bestT >= 1.0 &&
            (best.index + 1 until i).all { line[it] == line[it + 1] } && !turnsBack(line, best.index, i)

    /** Whether the route doubles back, by more than [TURNAROUND_DEG], from
     *  the segment at [from] to the one at [to]. */
    private fun turnsBack(line: List<LatLon>, from: Int, to: Int): Boolean {
        val before = segmentBearing(line, from) ?: return false
        val after = segmentBearing(line, to) ?: return false
        val diff = abs(after - before) % 360.0
        return min(diff, 360.0 - diff) > TURNAROUND_DEG
    }

    /** [LATER_LEG_MARGIN_METERS] in a window, none in a full search. */
    private fun laterLegMargin(windowed: Boolean): Double = if (windowed) LATER_LEG_MARGIN_METERS else 0.0

    /** How far [from] is along the segment it sat on, 0..1; 0 with no [from]. */
    private fun startT(line: List<LatLon>, from: Along?): Double {
        if (from == null) return 0.0
        val segment = segmentMeters(line[from.index], line[from.index + 1])
        return if (segment > 0.0) ((from.meters - from.indexMeters) / segment).coerceIn(0.0, 1.0) else 0.0
    }

    /** The point [t] of the way from [a] to [b], 0..1. */
    private fun interpolate(a: LatLon, b: LatLon, t: Double): LatLon =
        LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)

    /** Compass bearing of the segment starting at `line[i]`, or null where
     *  there is no direction to report: past the last vertex, or on a segment
     *  of zero length — a router can repeat a point, and calling that north
     *  would swing a heading-up camera on a straight road. */
    private fun segmentBearing(line: List<LatLon>, i: Int): Double? {
        val a = line.getOrNull(i) ?: return null
        val b = line.getOrNull(i + 1) ?: return null
        return if (a == b) null else RoadRoulette.bearingDeg(a, b)
    }

    /** Straight-line metres between two neighbouring route points. */
    private fun segmentMeters(a: LatLon, b: LatLon): Double {
        val mPerLat = 111_320.0
        val mPerLon = mPerLat * cos((a.lat + b.lat) / 2.0 * PI / 180.0)
        return hypot((b.lon - a.lon) * mPerLon, (b.lat - a.lat) * mPerLat)
    }

    /**
     * Map camera zoom while following or navigating, expressed as an offset from
     * the user's preferred [baseZoom] (Settings > Map): out a little at speed so
     * you see further ahead, in near a turn so the maneuver is legible. Bounded
     * to ±2 levels so the base zoom is always what you mostly get.
     *
     * "Near" is measured in seconds as well as metres: at motorway speed 60 m
     * is under two seconds, too short for the eased camera to get there, so an
     * exit used to pass at the zoomed-out highway level. Near a turn the
     * speed's zoom-out is also dropped, so the maneuver is as legible on a
     * motorway exit as at a city junction.
     *
     * Pass [distanceToTurnMeters] = [Double.MAX_VALUE] when there is no route.
     */
    fun cameraZoom(baseZoom: Double, speedMps: Double, distanceToTurnMeters: Double): Double {
        val speedOffset = when {
            speedMps < 3.0 -> 1.0     // stopped / walking pace
            speedMps < 8.0 -> 0.5     // city streets
            speedMps < 14.0 -> 0.0    // arterial
            speedMps < 22.0 -> -0.75  // fast road
            else -> -1.5              // highway
        }
        // Below ~15 m/s the metres decide, as they always did; above it the seconds do.
        val secondsToTurn = distanceToTurnMeters / max(speedMps, 1.0)
        val nearness = when {
            distanceToTurnMeters < 60.0 || secondsToTurn < 5.0 -> 1.0
            distanceToTurnMeters < 150.0 || secondsToTurn < 10.0 -> 0.5
            else -> 0.0
        }
        val offset = min(speedOffset, 0.0) * (1.0 - nearness) + max(speedOffset, 0.0) + 1.5 * nearness
        return min(20.0, max(3.0, baseZoom + offset.coerceIn(-2.0, 2.0)))
    }
}

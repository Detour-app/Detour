package com.jellemax.detour.map.drivesim

import com.jellemax.detour.data.LatLon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Flat local east/north metres around [origin], for building synthetic roads
 * and adding GPS error in metres. Equirectangular: exact enough over the few
 * kilometres a bench scenario spans, and the same approximation
 * [com.jellemax.detour.data.NavEngine] snaps with.
 */
internal class Enu(val origin: LatLon) {
    private val mPerLat = METERS_PER_DEG_LAT
    private val mPerLon = METERS_PER_DEG_LAT * cos(origin.lat * PI / 180.0)

    fun toLatLon(east: Double, north: Double): LatLon =
        LatLon(origin.lat + north / mPerLat, origin.lon + east / mPerLon)

    fun east(p: LatLon): Double = (p.lon - origin.lon) * mPerLon
    fun north(p: LatLon): Double = (p.lat - origin.lat) * mPerLat

    /** [p] moved [east]/[north] metres. */
    fun shift(p: LatLon, east: Double, north: Double): LatLon =
        toLatLon(east(p) + east, north(p) + north)

    companion object {
        const val METERS_PER_DEG_LAT = 111_320.0
    }
}

/**
 * A polyline in local metres with its cumulative length, so a rider can be
 * placed at any distance along it. Vertices are what the builder produced;
 * nothing here resamples.
 */
internal class SimPath(val enu: Enu, val xy: List<Pair<Double, Double>>) {
    init {
        require(xy.size >= 2) { "a path needs two points" }
    }

    val cum: DoubleArray = DoubleArray(xy.size).also { c ->
        for (i in 1 until xy.size) {
            c[i] = c[i - 1] + hypot(xy[i].first - xy[i - 1].first, xy[i].second - xy[i - 1].second)
        }
    }
    val length: Double get() = cum.last()
    val latLons: List<LatLon> = xy.map { enu.toLatLon(it.first, it.second) }

    /** Index of the segment holding distance [s] (clamped to the path). */
    private fun segmentAt(s: Double): Int {
        var lo = 0
        var hi = xy.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (cum[mid] <= s) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** East/north metres at [s] metres along. */
    fun pointAt(s: Double): Pair<Double, Double> {
        val c = s.coerceIn(0.0, length)
        val i = segmentAt(c)
        val segLen = cum[i + 1] - cum[i]
        val t = if (segLen == 0.0) 0.0 else (c - cum[i]) / segLen
        val (ax, ay) = xy[i]
        val (bx, by) = xy[i + 1]
        return Pair(ax + t * (bx - ax), ay + t * (by - ay))
    }

    /** Compass course (degrees from north) of travel at [s]. */
    fun courseAt(s: Double): Double {
        val i = segmentAt(s.coerceIn(0.0, length))
        val (ax, ay) = xy[i]
        val (bx, by) = xy[i + 1]
        return (atan2(bx - ax, by - ay) * 180.0 / PI + 360.0) % 360.0
    }

    /**
     * This path as a rider rides it: each corner cut by an arc of about
     * [radiusMeters], so position and course turn together over a few seconds
     * instead of the course flipping at a vertex. A router's polyline has sharp
     * corners; a rider does not, and a heading check fed an instant 90° flip
     * sees more disagreement than the field ever produces. Turns over 150° (a
     * U-turn on the same tarmac) are left sharp.
     */
    fun rounded(radiusMeters: Double = 12.0): SimPath {
        // Corners only: drop vertices the road runs straight through.
        val keep = mutableListOf(xy.first())
        for (i in 1 until xy.size - 1) {
            if (turnDeg(keep.last(), xy[i], xy[i + 1]) > 0.5) keep.add(xy[i])
        }
        keep.add(xy.last())
        val out = mutableListOf(keep.first())
        for (i in 1 until keep.size - 1) {
            val p = keep[i]
            val a = keep[i - 1]
            val b = keep[i + 1]
            val theta = turnDeg(a, p, b)
            if (theta > 150.0) {
                out.add(p)
                continue
            }
            val inLen = hypot(p.first - a.first, p.second - a.second)
            val outLen = hypot(b.first - p.first, b.second - p.second)
            val d = min(radiusMeters * tan(theta * PI / 360.0), 0.45 * min(inLen, outLen))
            val s0 = Pair(p.first - (p.first - a.first) / inLen * d, p.second - (p.second - a.second) / inLen * d)
            val s1 = Pair(p.first + (b.first - p.first) / outLen * d, p.second + (b.second - p.second) / outLen * d)
            // A quadratic Bézier through the corner: close enough to an arc here.
            for (k in 0..ARC_POINTS) {
                val u = k.toDouble() / ARC_POINTS
                val w0 = (1 - u) * (1 - u)
                val w1 = 2 * (1 - u) * u
                val w2 = u * u
                out.add(
                    Pair(
                        w0 * s0.first + w1 * p.first + w2 * s1.first,
                        w0 * s0.second + w1 * p.second + w2 * s1.second,
                    ),
                )
            }
        }
        out.add(keep.last())
        return SimPath(enu, out)
    }

    private fun turnDeg(a: Pair<Double, Double>, p: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val inDeg = atan2(p.first - a.first, p.second - a.second)
        val outDeg = atan2(b.first - p.first, b.second - p.second)
        var d = abs(outDeg - inDeg) * 180.0 / PI
        if (d > 180.0) d = 360.0 - d
        return d
    }

    /**
     * Metres along the path of the point nearest [p]. With [near], only
     * segments within [window] metres of that distance are searched: on a
     * path that rides the same road twice, the nearest point overall can be
     * on the other leg. [behind] narrows the window's back half, for a caller
     * that knows the answer can only have moved forward.
     */
    fun nearestS(p: LatLon, near: Double? = null, window: Double = 60.0, behind: Double = window): Double {
        val px = enu.east(p)
        val py = enu.north(p)
        var best = 0.0
        var bestD = Double.MAX_VALUE
        for (i in 0 until xy.size - 1) {
            if (near != null && (cum[i + 1] < near - behind || cum[i] > near + window)) continue
            val (ax, ay) = xy[i]
            val dx = xy[i + 1].first - ax
            val dy = xy[i + 1].second - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
            val d = hypot(ax + t * dx - px, ay + t * dy - py)
            if (d < bestD) {
                bestD = d
                best = cum[i] + t * (cum[i + 1] - cum[i])
            }
        }
        return best
    }

    /**
     * Distances along the path of its corners, each with the total turn in
     * degrees: what the speed profile slows down for. A run of turning
     * vertices closer than [mergeMeters] apart is one corner (a [rounded] arc
     * is many small turns), placed at its middle; only corners turning more
     * than [minTurnDeg] in total count.
     */
    fun corners(minTurnDeg: Double = 25.0, mergeMeters: Double = 15.0): List<Pair<Double, Double>> {
        val out = mutableListOf<Pair<Double, Double>>()
        var runStart = -1.0
        var runEnd = -1.0
        var runTurn = 0.0
        fun flush() {
            if (runStart >= 0 && abs(runTurn) > minTurnDeg) out.add((runStart + runEnd) / 2 to abs(runTurn))
            runStart = -1.0
            runTurn = 0.0
        }
        for (i in 1 until xy.size - 1) {
            val inDeg = atan2(xy[i].first - xy[i - 1].first, xy[i].second - xy[i - 1].second)
            val outDeg = atan2(xy[i + 1].first - xy[i].first, xy[i + 1].second - xy[i].second)
            var d = (outDeg - inDeg) * 180.0 / PI
            if (d > 180.0) d -= 360.0
            if (d < -180.0) d += 360.0
            if (abs(d) <= 0.5) continue
            if (runStart >= 0 && cum[i] - runEnd > mergeMeters) flush()
            if (runStart < 0) runStart = cum[i]
            runEnd = cum[i]
            runTurn += d
        }
        flush()
        return out
    }

    companion object {
        private const val ARC_POINTS = 8

        /** A unit vector for compass [deg]: (east, north). */
        fun heading(deg: Double): Pair<Double, Double> {
            val r = deg * PI / 180.0
            return Pair(sin(r), cos(r))
        }
    }
}

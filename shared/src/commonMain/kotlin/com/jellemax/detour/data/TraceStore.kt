package com.jellemax.detour.data

import kotlin.concurrent.Volatile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlin.math.pow

/**
 * Persists driven GPS traces (decimated polylines), one JSON array per line.
 * Powers the fog-of-war overlay: every trace is explored territory.
 *
 * A point is `[lat, lon, timeMs, speedKmh, leanDeg]`. The first two are all the
 * fog has ever needed and all older readers look at, so a friend's phone on an
 * older build still draws these lines — it just ignores the tail. Points written
 * before this existed are two long and read back with nulls for the rest.
 *
 * The tail is what the sync server unpacks into per-point rows for Home
 * Assistant; [timeMs] is what ties a point to the trip that was running at that
 * instant, since a trace line carries no trip id of its own.
 */
object TraceStore {

    private const val FILE_NAME = "traces.jsonl"

    /** A recorded point: where you were, when, and what the bike was doing.
     *  [leanDeg] is signed (positive leaning right) and null on a vehicle that
     *  doesn't measure lean. */
    data class TracePoint(
        val at: LatLon,
        val timeMs: Long,
        val speedKmh: Double,
        val leanDeg: Double?,
    )

    /** Bumped on every write so the map reloads traces immediately. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    /** Drops the parsed copy and tells the fog layer the ground moved — it
     *  redraws off [version], so without the bump it keeps showing the previous
     *  rider's territory until something else happens to change it. */
    fun reset() {
        cache = null
        pointsCache = null
        _version.update { it + 1 }
    }

    /**
     * The one parse of [FILE_NAME], tail and all, keyed on the [version] it was
     * read at.
     *
     * This file used to say "nothing is cached here", and that was true until
     * #82: MapScreen's `produceState` is keyed on [version], but a navigation
     * away and back disposes the composition, so the return re-read and
     * re-parsed the whole file for a version it had already parsed. #84 then
     * added a second reader — the Logbook's `TripTraces.readSegments`, which
     * needs the per-point timestamps [loadAll]'s coords projection drops — that
     * had the same problem. Both go through [loadAllPoints] now; [loadAll]
     * projects its result and caches that projection so the fog path still hits
     * a ready coords list. Every write path bumps [version], so a stale parse
     * cannot be served.
     *
     * Each held as one object rather than two fields so a concurrent reader
     * cannot see a matching version paired with the previous parse — the same
     * shape, and the same reason, as `Coverage.Cache`.
     */
    private class PointsCache(val version: Int, val segments: List<List<TracePoint>>) {
        /** Counted once here, so [cachedPointCount] is a field read. */
        val points = segments.sumOf { it.size }
    }

    @Volatile
    private var pointsCache: PointsCache? = null

    /** Points held by the parsed history cache, or null when nothing is
     *  parsed: the size of what a heap breadcrumb ([HeapLog]) asks about. */
    fun cachedPointCount(): Int? = pointsCache?.points

    private class Cache(val version: Int, val traces: List<List<LatLon>>)

    @Volatile
    private var cache: Cache? = null

    /** Held for a whole [rewrite], so two of them cannot each rename a file
     *  built from the same old one. Taken before [fileLock], never after. */
    private val rewriteLock = PlatformLock()

    /**
     * Held for every change to the file itself: an [append], a [clear], and the
     * two short ends of a [rewrite]. The main thread takes it on every flush of
     * a ride, so nothing that grows with the history may run under it (#1302).
     */
    private val fileLock = PlatformLock()

    /** How often the file was cleared, so a [rewrite] can tell that its lines
     *  are no longer wanted. Guarded by [fileLock]. */
    private var clears = 0

    fun append(trace: List<TracePoint>) {
        if (trace.size < 2) return
        val line = encodeLine(trace) + "\n"
        fileLock.withLock { accountFile(FILE_NAME).appendText(line) }
        _version.update { it + 1 }
    }

    /** One stored line: `[lat, lon, timeMs, speedKmh, leanDeg|null]` per point.
     *  The format [parsePoints] reads, pinned by PersistedFormatTest. */
    internal fun encodeLine(trace: List<TracePoint>): String = buildJsonArray {
        for (p in trace) addJsonArray {
            add(p.at.lat)
            add(p.at.lon)
            add(p.timeMs)
            add(round(p.speedKmh, 1))
            add(p.leanDeg?.let { JsonPrimitive(round(it, 1)) } ?: JsonNull)
        }
    }.string()

    /** Trace files are synced whole and grow with every ride; a tenth of a km/h
     *  or a degree is all the precision these are read at. */
    private fun round(v: Double, decimals: Int): Double {
        val f = 10.0.pow(decimals)
        return kotlin.math.round(v * f) / f
    }

    /**
     * Every stored line parsed with its tail kept, one entry per line, cached on
     * [version]. This is the one file read + JSON decode; [loadAll] projects
     * from it. Before #84 the history screen's `readTraceSegments` re-read and
     * re-parsed the whole file on every history open, every trip-detail open and
     * every GPX export with nothing memoising it. A write bumps [version], so a
     * stale parse is never served.
     */
    fun loadAllPoints(): List<List<TracePoint>> {
        val t = Perf.start()
        // Version read before the file, deliberately. A write landing between
        // the two stores newer content under the older key, so the next call
        // sees a mismatch and re-reads — one wasted parse. Reading the file
        // first would allow the opposite, which is a stale parse stamped with
        // the new version and served until the next write.
        val version = _version.value
        pointsCache?.let {
            if (it.version == version) {
                Perf.end(t, "TraceStore.loadAllPoints") {
                    listOf("segments" to it.segments.size, "hit" to 1)
                }
                return it.segments
            }
        }
        val f = accountFile(FILE_NAME)
        val lines = if (!f.exists()) emptyList() else f.readLines()
        val parsed = lines.mapNotNull { parsePoints(it) }
        pointsCache = PointsCache(version, parsed)
        Perf.end(t, "TraceStore.loadAllPoints") {
            listOf(
                "segments" to parsed.size,
                "points" to parsed.sumOf { it.size },
                "bytes" to lines.sumOf { it.length + 1 },
                "hit" to 0,
            )
        }
        return parsed
    }

    /** Coords-only view of [loadAllPoints], for the fog overlay and coverage —
     *  every older reader looks only at lat/lon. Projection cached separately so
     *  a fog redraw doesn't re-walk the whole point list, but there is no second
     *  file read or decode behind it. */
    fun loadAll(): List<List<LatLon>> {
        val t = Perf.start()
        val version = _version.value
        cache?.let {
            if (it.version == version) {
                Perf.end(t, "TraceStore.loadAll") {
                    listOf("segments" to it.traces.size, "hit" to 1)
                }
                return it.traces
            }
        }
        val projected = loadAllPoints().map { seg -> seg.map { it.at } }
        cache = Cache(version, projected)
        Perf.end(t, "TraceStore.loadAll") {
            listOf("segments" to projected.size, "points" to projected.sumOf { it.size }, "hit" to 0)
        }
        return projected
    }

    /** Decodes stored JSONL polylines, skipping any line that doesn't decode.
     *  Also used for the traces a friend's device wrote, which arrive in the
     *  same format but have never been near this file. */
    fun parseLines(lines: List<String>): List<List<LatLon>> = lines.mapNotNull { line ->
        try {
            jsonArrayOf(line).arrays()
                .map { p -> LatLon(p.optDouble(0), p.optDouble(1)) }
                .takeIf { it.size >= 2 }
        } catch (e: Exception) {
            null
        }
    }

    /** Decodes one stored line keeping the tail [parseLines] throws away — the
     *  timestamps are what tie a point to a trip, and what a GPX export needs
     *  to be a track rather than a bare shape. Null when the line doesn't
     *  decode or is too short to be a polyline. */
    fun parsePoints(line: String): List<TracePoint>? = try {
        jsonArrayOf(line).arrays().map { p ->
            TracePoint(
                at = LatLon(p.optDouble(0), p.optDouble(1)),
                // Points written before the tail existed are two long; the
                // getters below read those as "unknown" rather than failing.
                timeMs = p.optLong(2, -1L),
                speedKmh = p.optDouble(3, 0.0),
                leanDeg = if (p.isNull(4)) null else p.optDouble(4).takeIf { !it.isNaN() },
            )
        }.takeIf { it.size >= 2 }
    } catch (e: Exception) {
        null
    }

    /**
     * Drop every point recorded in [fromMs]..[toMs], for a deleted trip (#779).
     * A line is a flush of the tracker's buffer, not a trip, so one line can
     * straddle the window: its points either side are kept as separate lines.
     *
     * The bumped [version] is what makes the fog and [Coverage] drop the removed
     * points; both are keyed on it.
     */
    fun removeWindow(fromMs: Long, toMs: Long) {
        rewrite { current -> withoutWindow(current, fromMs, toMs).takeIf { it != current } }
    }

    /**
     * Replace the stored lines with what [change] makes of them; null leaves the
     * file alone.
     *
     * A ride can [append] at any point in here. The file only ever grows at its
     * end, so its length up front marks what [change] gets to see, and whatever
     * lies past that is copied over just before the rename (#1302). A [clear]
     * wins: the rewrite is dropped, since its lines are the ones just cleared.
     * So is one whose file shrank, because its folder was moved or deleted.
     *
     * The path is resolved once, before waiting for another rewrite, so a session
     * change halfway or in the queue cannot send one rider's traces to another's
     * folder (#73).
     */
    private fun rewrite(change: (List<String>) -> List<String>?) {
        val file = accountFile(FILE_NAME)
        rewriteLock.withLock {
            val (length, clearsAtStart) = fileLock.withLock { fileSystem.sizeOrZero(file) to clears }
            val lines = change(wellFormed(fileSystem.readLines(file, length))) ?: return@withLock
            var landed = false
            fileSystem.writeLinesAtomically(file, lines, land = { tmp ->
                fileLock.withLock {
                    if (clears == clearsAtStart && fileSystem.sizeOrZero(file) >= length) {
                        fileSystem.appendTail(from = file, offset = length, to = tmp)
                        fileSystem.atomicMove(tmp, file)
                        landed = true
                    }
                }
            })
            if (landed) _version.update { it + 1 }
        }
    }

    /** [lines] with the points in [fromMs]..[toMs] cut out. A line with no
     *  point inside is returned byte-for-byte, so sync still recognises it as
     *  already uploaded; a cut line becomes one line per run of at least two
     *  surviving points. A line that doesn't decode, and a point written before
     *  points carried a time, can't be placed in the window and are kept. */
    internal fun withoutWindow(lines: List<String>, fromMs: Long, toMs: Long): List<String> = lines.flatMap { line ->
        val points = parsePoints(line)
        if (points == null || points.none { it.timeMs in fromMs..toMs }) return@flatMap listOf(line)
        val runs = ArrayList<List<TracePoint>>()
        var run = ArrayList<TracePoint>()
        for (p in points) {
            if (p.timeMs in fromMs..toMs) {
                runs += run
                run = ArrayList()
            } else {
                run += p
            }
        }
        runs += run
        runs.filter { it.size >= 2 }.map { encodeLine(it) }
    }

    /** Called from the UI thread, so it does not wait for a running [rewrite]
     *  but makes it give up. */
    fun clear() {
        fileLock.withLock {
            accountFile(FILE_NAME).deleteIfExists()
            clears++
        }
        _version.update { it + 1 }
    }

    /** Raw JSONL lines, for server sync, minus any line [wellFormed] drops. */
    fun rawLines(): List<String> = wellFormed(accountFile(FILE_NAME).readLines())

    /**
     * [lines] without the ones the sync server would refuse (#942). A process
     * killed mid-[append] can leave a line that is NUL-filled, or NULs followed
     * by the tail of a line. The server rejects the whole /sync request when any
     * one line is not a JSON array (`TraceLineReader.IsWellFormed`), so one such
     * line stopped every sync from then on, trips and places included.
     *
     * NULs are stripped first, which recovers a whole line that landed after
     * the padding. What is still not an array is dropped; the local readers
     * already skip it, so no drawn point goes with it. [rewrite] reads
     * through here too, so the first sync that succeeds also clears it from disk.
     *
     * kotlinx parses a bare word such as `[a]` into an unquoted literal even
     * in strict mode, and the server's parser refuses it, so every unquoted
     * literal is checked as a JSON number, `true`, `false` or `null` too.
     */
    internal fun wellFormed(lines: List<String>): List<String> = lines.mapNotNull { raw ->
        val line = if ('\u0000' in raw) raw.replace("\u0000", "") else raw
        line.takeIf { it.isNotBlank() && isJsonArray(it) }
    }

    private fun isJsonArray(line: String): Boolean = try {
        Json.parseToJsonElement(line).let { it is JsonArray && it.isStrictJson() }
    } catch (e: SerializationException) {
        false
    }

    private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    private fun JsonElement.isStrictJson(): Boolean = when (this) {
        is JsonArray -> all { it.isStrictJson() }
        is JsonObject -> values.all { it.isStrictJson() }
        is JsonNull -> true
        is JsonPrimitive -> isString || content == "true" || content == "false" || JSON_NUMBER.matches(content)
    }

    /**
     * Overwrite the store with merged lines from the sync server, keeping every
     * line appended since [uploaded] was read. A recording trip flushes a line
     * every 200 points and the /sync round trip can take minutes; replacing
     * with the server's copy alone dropped a line flushed in between, which the
     * server never received either (#693).
     *
     * The file is re-read here for the lines stored during the round trip;
     * [rewrite] covers the ones appended after that.
     */
    fun replaceLines(lines: List<String>, uploaded: Set<String>) {
        val t = Perf.start()
        var kept = emptyList<String>()
        rewrite { current -> withUnsynced(lines, uploaded, current).also { kept = it } }
        Perf.end(t, "TraceStore.replaceLines") {
            listOf("segments" to kept.size, "bytes" to kept.sumOf { it.length + 1 })
        }
    }

    /** [server]'s lines, then each [current] line that was neither in the
     *  upload ([uploaded]) nor already returned by the server. */
    internal fun withUnsynced(server: List<String>, uploaded: Set<String>, current: List<String>): List<String> {
        val serverLines = server.filter { it.isNotBlank() }
        val returned = serverLines.toHashSet()
        return serverLines + current.filter { it.isNotBlank() && it !in uploaded && it !in returned }
    }
}

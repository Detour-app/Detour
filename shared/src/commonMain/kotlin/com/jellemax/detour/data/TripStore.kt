package com.jellemax.detour.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class Trip(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val distanceMeters: Double,
    val topSpeedMps: Double,
    val maxLeanAngleDeg: Double = 0.0,
    val maxGForce: Double = 0.0,
    val destinationLat: Double?,
    val destinationLon: Double?,
    /** Which vehicle this was. Trips saved before modes existed read as CAR. */
    val mode: TravelMode = TravelMode.CAR,
    val drivingStats: DrivingStats = DrivingStats(),
    /** Where the peaks, hard events and stops above happened (#444). */
    val moments: TripMoments = TripMoments(),
    /** Whether [maxGForce] (and [TripMoments.maxG]) is the vehicle's own
     *  horizontal load (#478). False for every trip recorded before: those
     *  read the raw accelerometer, gravity included, so 1-2 g for any drive —
     *  kept as stored, but not a number to show. */
    val gForceGravityFree: Boolean = false,
    /** What began the recording (#472). Null for every trip saved before it
     *  was recorded, and for iOS, which doesn't record it. */
    val startedBy: TripStart? = null,
    /** When the rider last edited this trip (its vehicle mode), epoch ms; 0
     *  when never edited (#486). The sync server keeps whichever copy has the
     *  newer stamp, so another device's stale copy can't revert the edit. */
    val editedAtMs: Long = 0L,
    /** The [SavedRoute.id] of the saved spin this trip rode (#590), or null.
     *  A reference, not a copy: the spin may since have been deleted, or never
     *  have existed on this device (saved routes do not sync, #592), so a
     *  reader looks it up and shows nothing when it is gone. */
    val spinRouteId: Long? = null,
) {
    val durationMs: Long get() = endTimeMs - startTimeMs
    val avgSpeedMps: Double
        get() = if (durationMs > 0) distanceMeters / (durationMs / 1000.0) else 0.0
}

/** What began a trip's recording (#472). A navigation trip handed to
 *  auto-detection when navigation ended still reads as navigation. */
enum class TripStart(val label: String) {
    AUTO_DETECT("Auto-detected"),
    NAVIGATION("Navigation"),
    ANDROID_AUTO("Android Auto navigation"),
    ;

    companion object {
        fun of(name: String): TripStart? = entries.firstOrNull { it.name == name }
    }
}

/** Per-trip driving-behavior stats (maxke24/Detour#61). All thresholds that feed
 *  these are provisional — not yet calibrated against real recorded trips. A trip
 *  saved before this existed decodes with every field at its zero/empty default,
 *  indistinguishable from "recorded and found nothing" — same caveat [Trip.maxGForce]
 *  already carries. */
data class DrivingStats(
    val hardBrakeCount: Int = 0,
    val hardAccelCount: Int = 0,
    val hardCornerCount: Int = 0,
    val secondsOverLimit: Long = 0,
    val pctOverLimit: Double = 0.0,
    val roadTypeMeters: Map<HighwayClass, Double> = emptyMap(),
    val twistinessScore: Double = 0.0,
    val stopCount: Int = 0,
    val idleMs: Long = 0,
    /** Percentage (0-100) of this trip's location fixes where fresh OBD2 telemetry
     *  supplied the speed. 0.0 for trips recorded before OBD2 and for trips where
     *  no adapter ever fed a reading — the two are not distinguished, same as
     *  every other field here. */
    val obd2SpeedPct: Double = 0.0,
    /** OBD2 engine summary over the trip, sampled at the adapter's ~1 Hz poll
     *  rate while connected. All 0.0 when no adapter fed RPM/throttle — same
     *  "recorded nothing" caveat as the fields above. [pctWideOpenThrottle] is
     *  the share (0-100) of throttle samples above 90%. */
    val maxRpm: Double = 0.0,
    val maxThrottlePct: Double = 0.0,
    val pctWideOpenThrottle: Double = 0.0,
    val avgRpm: Double = 0.0,
    /** Total fuel burned over the trip, in millilitres (integer so a long
     *  integration doesn't drift), and the distance in metres covered while a
     *  fuel reading was actually live — the L/100km denominator, so a mid-trip
     *  disconnect can't make a partial measurement look like a whole-trip
     *  figure. Both 0 when no adapter fed a fuel reading, same "recorded nothing"
     *  caveat as the fields above. [fuelEstimated] is true when the rate came
     *  from the MAF estimate (petrol, stoichiometric) rather than the direct
     *  fuel-rate PID. */
    val fuelMilliliters: Long = 0,
    val fuelSampledMeters: Long = 0,
    val fuelEstimated: Boolean = false,
)

/** Persists finished trips as a JSON array in app-private storage. */
object TripStore {

    private const val FILE_NAME = "trips.json"
    private const val DELETED_FILE_NAME = "deleted_trips.json"
    private const val DELETED_WINDOWS_FILE_NAME = "deleted_trip_windows.json"
    private const val EDITED_FILE_NAME = "edited_modes.json"

    /** Longest ride whose window is removed, here and on the server, the same cap
     *  it applies itself (`DetourLimits.MaxDeletedRideWindow`). The times are wall clock,
     *  so a clock correction mid-ride can make one look years long, and that
     *  span would take later rides' location with it on every sync (#877). */
    internal const val MAX_DELETED_WINDOW_MS = 48L * 60 * 60 * 1000

    /**
     * Held for the whole of every read-modify-write of the four files above, so
     * two at once cannot each write a list missing the other's change (#1303).
     * Plain readers don't take it: a write replaces the file in one rename.
     *
     * Not reentrant on iOS, so nothing called under it may take it again.
     * [TraceStore.removeWindow] and [RiderTotals] stay outside: a service being
     * destroyed blocks the main thread on [save], which must not wait for a
     * trace rewrite or a fold of the whole history.
     */
    private val writeLock = PlatformLock()

    fun save(trip: Trip) {
        writeLock.withLock {
            // Under the lock and before recordSaved, so the number is this
            // function's own cost — a full load plus a full re-encode — without
            // the wait for another writer or the totals record folded in.
            val t = Perf.start()
            setAsideIfUnreadable()
            val existing = load()
            writeAll(listOf(trip) + existing)
            Perf.end(t, "TripStore.save") { listOf("trips" to existing.size) }
        }
        // After the write, not before: a totals record counting a trip the
        // file does not hold is the one drift the TTL would carry for a day.
        RiderTotals.recordSaved(trip)
    }

    /**
     * Correct a misclassified trip's vehicle (keyed by unique start time). The
     * override is also recorded locally and re-applied in [replaceRaw], so the
     * /sync merge — which returns the server's union and replaces the local
     * store — can't revert the edit before the server has accepted it. Once the
     * server echoes the same mode back, the override clears itself.
     */
    fun updateMode(startTimeMs: Long, mode: TravelMode) = writeLock.withLock {
        setAsideIfUnreadable()
        val trips = load()
        if (trips.none { it.startTimeMs == startTimeMs }) return@withLock
        val overrides = modeOverrides()
        overrides[startTimeMs] = mode.name
        writeModeOverrides(overrides)
        val editedAtMs = nowMs()
        writeAll(trips.map {
            if (it.startTimeMs == startTimeMs) it.copy(mode = mode, editedAtMs = editedAtMs) else it
        })
    }

    /**
     * Fold a post-hoc [DrivingStats] update into an already-saved trip (keyed by
     * unique start time) — e.g. the twistiness score, computed after [save] so
     * the trip itself isn't held hostage to an unbounded trace parse. A no-op if
     * the trip isn't found (deleted, or the save that should have preceded this
     * lost a race — either way there's nothing to update).
     *
     * Deliberately NOT a second [save] call: [save] has no dedup
     * (`writeAll(listOf(trip) + load())`), so calling it again here would add a
     * duplicate entry with the same startTimeMs rather than update the existing
     * one.
     */
    fun updateDrivingStats(startTimeMs: Long, drivingStats: DrivingStats) = writeLock.withLock {
        setAsideIfUnreadable()
        val trips = load()
        if (trips.none { it.startTimeMs == startTimeMs }) return@withLock
        writeAll(trips.map { if (it.startTimeMs == startTimeMs) it.copy(drivingStats = drivingStats) else it })
    }

    /**
     * Delete a trip (e.g. a false-positive auto-detection). The start time is
     * also tombstoned, so the server's copy — the /sync merge returns the union
     * and replaces the local store — can't quietly bring it back on the next
     * sync. Tombstones are honoured in [replaceRaw].
     *
     * Its trace goes with it (owner decision on #696), which is what shrinks the
     * fog and the coverage percentages it fed. The window is kept for the server,
     * which has nothing else to find the trace by if it never got the ride's row
     * (#877), so it is written before the trip that knows it goes.
     *
     * A ride with an implausible span ([isPlausibleRide]) keeps its trace and
     * records no window: that span would cut every later ride out of the file.
     */
    fun delete(startTimeMs: Long) {
        val window = writeLock.withLock {
            setAsideIfUnreadable()
            val trips = load()
            val trip = trips.firstOrNull { it.startTimeMs == startTimeMs }
            val window = trip?.takeIf { isPlausibleRide(it.startTimeMs, it.endTimeMs) }
            if (window != null) writeDeletedWindows(deletedWindows() + (window.startTimeMs to window.endTimeMs))
            val tombstones = tombstones()
            tombstones.add(startTimeMs)
            writeTombstones(tombstones)
            writeAll(trips.filterNot { it.startTimeMs == startTimeMs })
            window
        }
        window?.let { TraceStore.removeWindow(it.startTimeMs, it.endTimeMs) }
        // The removed trip may have held the top speed, the longest ride or
        // the deepest lean, and a maximum cannot be walked backwards from the
        // record alone. A recompute is the only correct answer.
        RiderTotals.invalidate()
    }

    /**
     * Keep a trips.json that does not parse instead of letting the next write
     * replace it with a list built from [load]'s empty fallback (#694). The
     * bytes land in `trips.json.unreadable-<ms>` for manual recovery; sync
     * refills a signed-in rider's file from the server as before. Never throws
     * on bad content: the callers run in a service scope with no handler. A
     * failed read does throw and leaves the file alone, as [load] does anyway.
     */
    private fun setAsideIfUnreadable() {
        val f = accountFile(FILE_NAME)
        f.setAsideIfUnreadable(nowMs()) { decodeAll(it) }
    }

    private fun writeAll(trips: List<Trip>) {
        val array = buildJsonArray {
            for (t in trips) add(encode(t))
        }
        accountFile(FILE_NAME).writeText(array.string())
    }

    internal fun encode(t: Trip): JsonObject = buildJsonObject {
        put("startTimeMs", t.startTimeMs)
        put("endTimeMs", t.endTimeMs)
        put("distanceMeters", t.distanceMeters)
        put("topSpeedMps", t.topSpeedMps)
        put("maxLeanAngleDeg", t.maxLeanAngleDeg)
        put("maxGForce", t.maxGForce)
        put("destinationLat", t.destinationLat?.let { JsonPrimitive(it) } ?: JsonNull)
        put("destinationLon", t.destinationLon?.let { JsonPrimitive(it) } ?: JsonNull)
        put("mode", t.mode.name)
        put("drivingStats", encodeDrivingStats(t.drivingStats))
        put("moments", encodeTripMoments(t.moments))
        put("gForceGravityFree", t.gForceGravityFree)
        put("startedBy", t.startedBy?.name)
        put("editedAtMs", t.editedAtMs)
        put("spinRouteId", t.spinRouteId)
    }

    private fun encodeDrivingStats(d: DrivingStats): JsonObject = buildJsonObject {
        put("hardBrakeCount", d.hardBrakeCount)
        put("hardAccelCount", d.hardAccelCount)
        put("hardCornerCount", d.hardCornerCount)
        put("secondsOverLimit", d.secondsOverLimit)
        put("pctOverLimit", d.pctOverLimit)
        put("roadTypeMeters", buildJsonObject { d.roadTypeMeters.forEach { (k, v) -> put(k.name, v) } })
        put("twistinessScore", d.twistinessScore)
        put("stopCount", d.stopCount)
        put("idleMs", d.idleMs)
        put("obd2SpeedPct", d.obd2SpeedPct)
        put("maxRpm", d.maxRpm)
        put("maxThrottlePct", d.maxThrottlePct)
        put("pctWideOpenThrottle", d.pctWideOpenThrottle)
        put("avgRpm", d.avgRpm)
        put("fuelMilliliters", d.fuelMilliliters)
        put("fuelSampledMeters", d.fuelSampledMeters)
        put("fuelEstimated", d.fuelEstimated)
    }

    private fun decodeDrivingStats(o: JsonObject?): DrivingStats {
        if (o == null) return DrivingStats()
        return DrivingStats(
            hardBrakeCount = o.optLong("hardBrakeCount").toInt(),
            hardAccelCount = o.optLong("hardAccelCount").toInt(),
            hardCornerCount = o.optLong("hardCornerCount").toInt(),
            secondsOverLimit = o.optLong("secondsOverLimit"),
            pctOverLimit = o.optDouble("pctOverLimit", 0.0),
            roadTypeMeters = o.optObject("roadTypeMeters")?.let { rt ->
                HighwayClass.entries.mapNotNull { cls ->
                    val v = rt.optDouble(cls.name, Double.NaN)
                    if (v.isNaN()) null else cls to v
                }.toMap()
            } ?: emptyMap(),
            twistinessScore = o.optDouble("twistinessScore", 0.0),
            stopCount = o.optLong("stopCount").toInt(),
            idleMs = o.optLong("idleMs"),
            obd2SpeedPct = o.optDouble("obd2SpeedPct", 0.0),
            maxRpm = o.optDouble("maxRpm", 0.0),
            maxThrottlePct = o.optDouble("maxThrottlePct", 0.0),
            pctWideOpenThrottle = o.optDouble("pctWideOpenThrottle", 0.0),
            avgRpm = o.optDouble("avgRpm", 0.0),
            fuelMilliliters = o.optLong("fuelMilliliters"),
            fuelSampledMeters = o.optLong("fuelSampledMeters"),
            fuelEstimated = o.optBoolean("fuelEstimated"),
        )
    }

    fun load(): List<Trip> {
        val t = Perf.start()
        val f = accountFile(FILE_NAME)
        if (!f.exists()) {
            Perf.end(t, "TripStore.load") { listOf("trips" to 0, "bytes" to 0) }
            return emptyList()
        }
        val text = f.readText()
        val trips = try {
            decodeAll(text)
        } catch (e: Exception) {
            emptyList()
        }
        Perf.end(t, "TripStore.load") {
            listOf("trips" to trips.size, "bytes" to text.length)
        }
        return trips
    }

    /**
     * [load] for the one screen that can say so. A file that exists but does
     * not parse throws here instead of reading as an empty history: on the
     * trip-history screen that read as "No trips yet" over a full store, which
     * is the silence #191 is about. Every other reader — sync, badges,
     * coverage — wants the best-effort list [load] gives.
     */
    fun loadStrict(): List<Trip> {
        val f = accountFile(FILE_NAME)
        if (!f.exists()) return emptyList()
        return decodeAll(f.readText())
    }

    /** Every trip in [text], a trips file's contents. Throws on anything that
     *  is not a JSON array of trips; [load] swallows that, [loadStrict] does
     *  not. */
    internal fun decodeAll(text: String): List<Trip> =
        jsonArrayOf(text).objects().map { decodeTrip(it) }

    internal fun decodeTrip(o: JsonObject): Trip = Trip(
        startTimeMs = o.optLong("startTimeMs"),
        endTimeMs = o.optLong("endTimeMs"),
        distanceMeters = o.optDouble("distanceMeters", 0.0),
        topSpeedMps = o.optDouble("topSpeedMps", 0.0),
        maxLeanAngleDeg = o.optDouble("maxLeanAngleDeg", 0.0),
        maxGForce = o.optDouble("maxGForce", 0.0),
        destinationLat = if (!o.has("destinationLat")) null
            else o.optDouble("destinationLat").takeIf { !it.isNaN() },
        destinationLon = if (!o.has("destinationLon")) null
            else o.optDouble("destinationLon").takeIf { !it.isNaN() },
        mode = TravelMode.of(o.optString("mode")),
        drivingStats = decodeDrivingStats(o.optObject("drivingStats")),
        moments = decodeTripMoments(o.optObject("moments")),
        gForceGravityFree = o.optBoolean("gForceGravityFree"),
        startedBy = TripStart.of(o.optString("startedBy")),
        editedAtMs = o.optLong("editedAtMs"),
        spinRouteId = (o["spinRouteId"] as? JsonPrimitive)?.longOrNull,
    )

    /** Raw stored JSON array, for server sync. */
    fun rawJson(): String {
        val f = accountFile(FILE_NAME)
        return if (f.exists()) f.readText() else "[]"
    }

    /** Start instants deleted on this device, uploaded with the sync payload so
     *  the deletion reaches every other device instead of only being filtered
     *  out of the merge here. See [delete]. */
    fun deletedStartTimes(): Set<Long> = tombstones()

    /** Start to end of each ride deleted on this device since windows were
     *  recorded (#877). A ride deleted earlier, or only on another device, has
     *  no entry. Uploaded with [deletedStartTimes]. */
    fun deletedWindows(): Map<Long, Long> {
        val f = accountFile(DELETED_WINDOWS_FILE_NAME)
        if (!f.exists()) return emptyMap()
        return try {
            decodeDeletedWindows(f.readText())
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Fold rides deleted on another device into this one's tombstones (#778),
     *  so [replaceRaw] drops this device's copy and the next sync stops
     *  uploading it. Rewrites the file only when something is new. */
    fun addTombstones(startTimes: Collection<Long>) = writeLock.withLock {
        val tombstones = tombstones()
        if (tombstones.addAll(startTimes)) writeTombstones(tombstones)
    }

    /**
     * Overwrite the store with a merged JSON array from the sync server, after
     * dropping deleted trips (tombstones) and re-applying local vehicle-mode
     * edits — otherwise the server's copy would revert an edit or resurrect a
     * deletion on every sync. A mode override clears itself once the server
     * echoes the same value back or holds a newer edit, so it never masks a
     * genuine later change. See [mergeServerTrips].
     *
     * A trip saved here after the upload was read ([uploadedStarts]) is kept:
     * the server has not seen it, so its copy cannot carry it (#693). So is a
     * twistiness score worked out after it: see [withLocalScores].
     */
    fun replaceRaw(json: String, uploadedStarts: Set<Long>) {
        val t = Perf.start()
        val server = jsonArrayOf(json) // validate before overwriting
        val (trips, length) = writeLock.withLock { writeMerged(json, server, uploadedStarts) }
        Perf.end(t, "TripStore.replaceRaw") { listOf("trips" to trips, "bytes" to length) }
        // The merge is the server's union against ours: trips can arrive and
        // trips can vanish, so no increment is even definable from here.
        RiderTotals.invalidate()
    }

    /** [replaceRaw]'s merge and write, for a caller holding [writeLock]. [server]
     *  is [json] parsed. Returns how many trips and characters it wrote. */
    private fun writeMerged(json: String, server: JsonArray, uploadedStarts: Set<Long>): Pair<Int, Int> {
        // An unreadable local file has nothing to keep, and must not stop the
        // server's copy replacing it.
        val local = runCatching { jsonArrayOf(rawJson()) }.getOrDefault(JsonArrayEmpty)
        val incoming = withLocalScores(withUnsynced(server, uploadedStarts, local), local)
        val tombstones = tombstones()
        val overrides = modeOverrides()
        if (tombstones.isEmpty() && overrides.isEmpty()) {
            // Same instance when nothing local was kept: write the server's text
            // as is rather than re-encoding the whole history.
            val text = if (incoming === server) json else incoming.string()
            accountFile(FILE_NAME).writeText(text)
            return incoming.objects().size to text.length
        }
        val localEditedAtMs =
            if (overrides.isEmpty()) emptyMap() else load().associate { it.startTimeMs to it.editedAtMs }
        val overrideCount = overrides.size
        val kept = mergeServerTrips(incoming, tombstones, overrides, localEditedAtMs)
        if (overrides.size != overrideCount) writeModeOverrides(overrides)
        val text = kept.string()
        accountFile(FILE_NAME).writeText(text)
        return kept.size to text.length
    }

    /** [server] with each [local] trip that was neither uploaded
     *  ([uploadedStarts]) nor returned by the server put in front, where
     *  [save] puts a new trip. [server] itself when there is none. */
    internal fun withUnsynced(server: JsonArray, uploadedStarts: Set<Long>, local: JsonArray): JsonArray {
        val returned = server.objects().mapTo(HashSet()) { it.optLong("startTimeMs") }
        val unsynced = local.objects().filter {
            val start = it.optLong("startTimeMs")
            start !in uploadedStarts && start !in returned
        }
        return if (unsynced.isEmpty()) server else JsonArray(unsynced + server)
    }

    /**
     * [incoming] with this device's twistiness score on each trip the server
     * holds without one; [incoming] itself when there is none. The score is worked
     * out after the ride is saved ([updateDrivingStats]), so a sync in between
     * uploads a 0, and its answer would reset the score for good (#1303).
     *
     * `editedAtMs` stays as it is: a score must not beat a vehicle change made on
     * another device. The server takes a tie, so the next upload carries it.
     */
    internal fun withLocalScores(incoming: JsonArray, local: JsonArray): JsonArray {
        val scores = local.objects()
            .associate { it.optLong("startTimeMs") to twistinessOf(it) }
            .filterValues { it > 0.0 }
        var changed = false
        val scored = incoming.map { trip ->
            val score = (trip as? JsonObject)?.let { scores[it.optLong("startTimeMs")] }
            if (score == null || twistinessOf(trip) > 0.0) return@map trip
            changed = true
            val stats = trip.optObject("drivingStats").orEmpty() + ("twistinessScore" to JsonPrimitive(score))
            JsonObject(trip + ("drivingStats" to JsonObject(stats)))
        }
        return if (changed) JsonArray(scored) else incoming
    }

    private fun twistinessOf(trip: JsonObject): Double =
        trip.optObject("drivingStats")?.optDouble("twistinessScore", 0.0) ?: 0.0

    /**
     * The merge [replaceRaw] stores: [incoming] minus [tombstones], with each
     * pending mode override re-applied together with the local edit stamp, so
     * the next upload carries the stamp the rider's edit was made at, not the
     * server copy's (#486).
     *
     * An override is removed from [overrides] once the server echoes its mode
     * back, or once the server copy's `editedAtMs` is newer than the local one —
     * another device edited the trip after this one, and the server kept that
     * edit. Re-applying it under the server's stamp would re-upload the older
     * edit as a tie the server accepts, and the two devices would trade the
     * mode back and forth.
     */
    internal fun mergeServerTrips(
        incoming: JsonArray,
        tombstones: Set<Long>,
        overrides: MutableMap<Long, String>,
        localEditedAtMs: Map<Long, Long>,
    ): JsonArray = buildJsonArray {
        for (o in incoming.objects()) {
            val start = o.optLong("startTimeMs")
            if (start in tombstones) continue
            val wanted = overrides[start]
            val localStamp = localEditedAtMs[start] ?: 0L
            when {
                wanted == null -> add(o)
                o.optString("mode") == wanted || o.optLong("editedAtMs") > localStamp -> {
                    overrides.remove(start) // server caught up or holds a newer edit
                    add(o)
                }
                // Keep the local correction. JsonObject is immutable, so the
                // replacement is a copy with the two keys swapped rather than
                // in-place puts.
                else -> add(JsonObject(
                    o + ("mode" to JsonPrimitive(wanted)) + ("editedAtMs" to JsonPrimitive(localStamp)),
                ))
            }
        }
    }

    private fun tombstones(): MutableSet<Long> {
        val f = accountFile(DELETED_FILE_NAME)
        if (!f.exists()) return mutableSetOf()
        return try {
            decodeTombstones(f.readText())
        } catch (e: Exception) {
            mutableSetOf()
        }
    }

    private fun writeTombstones(ids: Set<Long>) {
        accountFile(DELETED_FILE_NAME).writeText(encodeTombstones(ids))
    }

    /** deleted_trips.json: a JSON array of deleted trips' startTimeMs. */
    internal fun decodeTombstones(text: String): MutableSet<Long> {
        val array = jsonArrayOf(text)
        return array.indices.map { array.optLong(it) }.toMutableSet()
    }

    internal fun encodeTombstones(ids: Set<Long>): String =
        buildJsonArray { ids.forEach { add(it) } }.string()

    private fun writeDeletedWindows(windows: Map<Long, Long>) {
        accountFile(DELETED_WINDOWS_FILE_NAME).writeText(encodeDeletedWindows(windows))
    }

    /** Whether a deleted ride's span may be removed, here and on the server. When
     *  it may not, the start tombstone alone records the deletion. */
    internal fun isPlausibleRide(startTimeMs: Long, endTimeMs: Long): Boolean =
        endTimeMs >= startTimeMs && endTimeMs - startTimeMs <= MAX_DELETED_WINDOW_MS

    /** deleted_trip_windows.json: an object of startTimeMs (as a string key) → endTimeMs. */
    internal fun decodeDeletedWindows(text: String): Map<Long, Long> {
        val windows = jsonObjectOf(text)
        return windows.keys.associate { it.toLong() to windows.optLong(it) }
    }

    internal fun encodeDeletedWindows(windows: Map<Long, Long>): String =
        buildJsonObject { windows.forEach { (start, end) -> put(start.toString(), end) } }.string()

    /** Local vehicle-mode corrections, startTimeMs → mode name, pending until
     *  the server echoes them back. */
    private fun modeOverrides(): MutableMap<Long, String> {
        val f = accountFile(EDITED_FILE_NAME)
        if (!f.exists()) return mutableMapOf()
        return try {
            decodeModeOverrides(f.readText())
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun writeModeOverrides(map: Map<Long, String>) {
        accountFile(EDITED_FILE_NAME).writeText(encodeModeOverrides(map))
    }

    /** edited_modes.json: an object of startTimeMs (as a string key) → mode name. */
    internal fun decodeModeOverrides(text: String): MutableMap<Long, String> =
        jsonObjectOf(text).entries
            .associateTo(mutableMapOf()) { (k, v) -> k.toLong() to v.toString().trim('"') }

    internal fun encodeModeOverrides(map: Map<Long, String>): String =
        buildJsonObject { map.forEach { (start, mode) -> put(start.toString(), mode) } }.string()
}

package com.jellemax.detour.data

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Bidirectional sync with the rider's own server (see backend/README.md). One
 * POST uploads local trips, fog-of-war traces, badges, ride titles, saved
 * places and routes, and the aggregate stats friends are allowed to see; the
 * server merges them with its copy and returns the union, which replaces the
 * local stores (keeping what was written locally while the request was
 * out). Deleting and reinstalling the app therefore restores everything on
 * the first sync.
 *
 * The server keys everything on the signed-in rider, so syncing requires a
 * session ([Auth]). Traces and trips are only ever returned to their owner.
 */
object SyncClient {

    data class SyncResult(val trips: Int, val traces: Int, val badges: Int)

    /** Below this age, [syncIfDue] treats the last sync as still fresh and
     *  skips the round trip — the launch-time auto-sync is the only caller
     *  gated this way; manual "sync now" and the post-toggle/post-trip syncs
     *  call [sync] directly. */
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 5 * 60_000L

    /** One sync at a time. The launch sync, the trip-end sync and "Sync now"
     *  can overlap, and each response replaces the stores: whichever landed
     *  last won, even an older one (#693). A [Mutex], not [SingleFlight]: a
     *  trip-end sync arriving mid-flight carries a trip the running one did
     *  not upload, so it must wait and run, not be dropped. */
    private val syncLock = Mutex()

    /** Effective API base: the one server address the user set (Settings) →
     *  baked default. The custom address still wins, which is what lets someone
     *  point a release APK at their own server. */
    fun url(): String? =
        RoutingServer.apiBase(RoutingServer.loadCustom()).ifBlank { null }

    fun configured(): Boolean = url() != null

    /** Same as [sync], but skipped if a sync succeeded within the last five
     *  minutes — the launch-time auto-sync is a full-history round trip
     *  ([sync]'s doc comment), and re-paying that on every cold start when
     *  nothing has changed is exactly the unconditional cost this exists to
     *  avoid. Returns null when skipped. */
    suspend fun syncIfDue(): SyncResult? = syncLock.withLock {
        Settings.init()
        // Inside the lock, so a launch sync queued behind another sees the
        // stamp that one just wrote.
        if (nowMs() - Settings.lastSyncMs() < AUTO_SYNC_MIN_INTERVAL_MS) null else syncRecorded()
    }?.also { HereKeySync.reconcile() }

    /**
     * `@Throws(Exception::class)`, here and on every other exported `suspend`
     * function Swift calls directly: Kotlin/Native only turns a thrown
     * `CancellationException` into an `NSError` on its own — anything else a
     * `suspend` function throws aborts the process before a Swift `catch`
     * ever runs (Kotlin/Native's own docs on Objective-C/Swift interop say so
     * plainly). Every `try await` under `iosApp/Detour/` was one network
     * error away from that until this annotation went in.
     *
     * `Exception` rather than [okio.IOException]: what this module's
     * `suspend` functions actually raise is [AuthException] or
     * [HttpStatusException] (both `IOException` — see `Api.kt`/`Http.kt`),
     * but a server that answers something the wire format doesn't expect
     * surfaces as a kotlinx-serialization failure, and that is an
     * `IllegalArgumentException`, not an `IOException`. Naming only
     * `IOException` would leave the app terminating on exactly the response
     * an unfriendly server sends. `Exception` also lets a genuine
     * programming error through, which then reaches the rider as "something
     * went wrong" instead of crashing loudly into a bug report — a
     * deliberate trade, made because every one of these call sites already
     * has a `catch` that reports to the user, and a wrong-ish message on a
     * phone beats an aborted process. A no-op on Android/JVM, where
     * `@Throws` has nothing to attach to.
     *
     * Two more things this choice accepts, worth recording since that's this
     * comment's whole job:
     *
     * `Exception` also covers `CancellationException` (it's an
     * `IllegalStateException`), which is not a gap — it's why a coroutine
     * cancelled out from under a Swift caller (a `.task(id:)` whose key
     * changed mid-await, say) now arrives there as an ordinary `NSError`
     * instead of as Swift's own `CancellationError`. A `catch` on the Swift
     * side that doesn't check `Task.isCancelled` before reporting will treat
     * the rider's own cancellation as a failure worth an alert. See
     * `FriendsScreen.swift`'s `reload()` for where that actually bit, and
     * its comment for the fix; the two comments should be read together.
     *
     * It does **not** cover `Error`/`Throwable` subclasses — only
     * `Exception` and below. `OutOfMemoryError`, `AssertionError`, and the
     * `NotImplementedError` a bare `TODO()` throws all still abort the
     * process before reaching Swift. Deliberate: those are conditions a
     * `catch` reporting "something went wrong" to the rider would only
     * mislabel, not meaningfully recover from.
     *
     * Not repeated at every other site this reasoning applies to — read it
     * here.
     */
    @Throws(Exception::class)
    suspend fun sync(): SyncResult = syncLock.withLock { syncRecorded() }
        // Outside the lock: the HERE key has its own (HereKeySync.reconcile), and
        // a sign-in reconciles without ever holding this one (#905).
        .also { HereKeySync.reconcile() }

    /** One sync, with its failure recorded in [EventLog] before it reaches the
     *  caller. Cancellation is not a failure and is not recorded. */
    private suspend fun syncRecorded(): SyncResult = try {
        syncLocked()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        EventLog.record(EventKind.SYNC_ERROR, syncErrorDetail(e))
        throw e
    }

    /** The status code or the exception's class, never its message: a message
     *  can carry the server address or a query string, and the log may end up
     *  in a problem report (#811). */
    internal fun syncErrorDetail(e: Exception): String =
        if (e is HttpStatusException) "sync HTTP ${e.code}" else "sync ${e::class.simpleName}"

    private suspend fun syncLocked(): SyncResult {
        Settings.init()

        // Signed in but with nothing to key a bucket on: the files being read
        // below belong to the anonymous bucket, which is not this session's.
        // Uploading them is precisely #73, so this refuses instead. A sync
        // that does not happen is recoverable; one that puts another rider's
        // history into this account is not.
        if (Account.signedIn && AccountScope.current() == AccountScope.ANONYMOUS) {
            throw AuthException("Sign out and sign in again to link this device's rides to your account.")
        }

        // The check above is point-in-time; the POST below suspends for a full
        // history round trip, and the write-back after it re-resolves
        // accountFile() fresh (deliberately — see Files.kt). Between the two,
        // Auth.clear() or Auth.store() can move the bucket out from under this
        // call: the launch sync runs on a scope that is never cancelled
        // (app/data/AndroidSync.kt), so a sign-out mid-flight would write this
        // rider's entire server-side history into `_local`, and a sign-in
        // would write it into the next rider's bucket for their next sync to
        // upload — #73 again, on the function this guard exists to protect.
        // Same epoch capture FriendsStore.reload and CirclesStore use.
        val epoch = Auth.sessionEpoch.value

        // Two labels for this function, not one: the payload build is local work
        // that grows with the rider's history, the round trip is a network cost
        // that does not, and one number covering both would let mirror latency
        // swamp the growth this is watching for. The comment below already says
        // this leg "on a year of riding is seconds, not instants" — measured
        // never, until now.
        val buildMark = Perf.start()
        val fogEditsAtUpload = Settings.shareFogEdits()

        // Kept for the write-back: anything stored after these reads is not in
        // the server's answer and must survive it (#693).
        val uploadedTrips = tripsForUpload()
        val uploadedLines = TraceStore.rawLines()
        val uploadedPlaces = SavedPlaces.rawJson()
        val uploadedRoutes = RouteStore.forUpload()
        val payload = buildJsonObject {
            put("trips", uploadedTrips)
            putTripDeletions()
            put("traces", buildJsonArrayOfStrings(uploadedLines))
            put("badges", jsonObjectOf(BadgeStore.rawJson()))
            put("tripTitles", TripTitleStore.toUpload(TripTitleStore.loadEntries()))
            putSavedPlaces(uploadedPlaces, uploadedRoutes)
            // Coverage is the only stat the server can't derive from the trips it
            // already holds — it needs the boundaries, which only we have.
            put("stats", BadgeStore.stats(Coverage.compute()).toJson())
            shareFogForUpload(Settings.shareFogPending(), Settings.shareFog.value)?.let { put("shareFog", it) }
        }

        // Again, immediately before the POST. The capture above guards the
        // write-back; it does not guard the upload, because every field in
        // `payload` was read before Api.request resolves the bearer. A
        // session change in between sends this rider's history under the next
        // rider's token — #73 verbatim, and not a narrow window either:
        // Coverage.compute() walks every trace point against every boundary
        // and TraceStore.rawLines() reads a multi-megabyte file, which on a
        // year of riding is seconds, not instants.
        if (epoch != Auth.sessionEpoch.value) return SyncResult(0, 0, 0)

        // Array sizes off the built payload, which are O(1). Re-serialising it
        // for a byte count would repeat the multi-megabyte encode this call just
        // paid for, purely to describe it.
        Perf.end(buildMark, "SyncClient.sync.build") {
            listOf(
                "trips" to (payload.optArray("trips")?.size ?: 0),
                "traces" to (payload.optArray("traces")?.size ?: 0),
            )
        }
        val postMark = Perf.start()
        // Full-history upload + server-side merge; the 30s default is not enough
        // once the trace file is several MB and the self-hosted server goes quiet
        // for tens of seconds while it decompresses and merges. This bounds both
        // the whole call and the between-bytes gap (see Http.request).
        val merged = Api.requestJson("POST", "/sync", payload, readTimeoutMs = 120_000)
        Perf.end(postMark, "SyncClient.sync.post") {
            listOf(
                "trips" to (merged.optArray("trips")?.size ?: 0),
                "traces" to (merged.optArray("traces")?.size ?: 0),
            )
        }
        if (epoch != Auth.sessionEpoch.value) {
            // Whoever this response belongs to is no longer who this device is
            // signed in as. Nothing is written — not the stores, and not
            // lastSyncMs, which would otherwise let this discarded round trip
            // suppress the new session's own launch sync for five minutes.
            // Reported as a sync that brought nothing back rather than as a
            // failure: the POST did succeed, the server has the upload, and
            // the only untrue thing to say here would be a count of records
            // that did not land.
            return SyncResult(0, 0, 0)
        }
        val trips = merged.optArray("trips") ?: JsonArrayEmpty
        val traces = merged.optArray("traces") ?: JsonArrayEmpty
        val badges = merged.optObject("badges") ?: jsonObjectOf("{}")

        writeBackTrips(merged, trips, uploadedTrips)
        TraceStore.replaceLines(traces.indices.map { traces.optString(it) }, uploadedLines.toHashSet())
        BadgeStore.replaceRaw(badges.string())
        writeBackOptional(merged, fogEditsAtUpload, uploadedPlaces, uploadedRoutes)
        Settings.setLastSyncMs(nowMs())
        return SyncResult(trips.size, traces.size, badges.size)
    }

    private fun writeBackTrips(merged: JsonObject, trips: JsonArray, uploadedTrips: JsonArray) {
        // Before the trips: a ride another device deleted is dropped by the
        // tombstone filter in replaceRaw rather than kept as "uploaded but not
        // returned" luck, and it stays out of every later upload (#778).
        TripStore.addTombstones(deletedTripStarts(merged))
        TripStore.replaceRaw(trips.string(), uploadedTrips.objects().mapTo(HashSet()) { it.optLong("startTimeMs") })
        // replaceRaw just invalidated the totals record — the merge is the
        // server's union against ours, so the delta is not knowable here. Refold
        // it now rather than leaving the bill for whichever screen opens next:
        // sync is already off the main thread on both platforms (a
        // Dispatchers.IO scope in AndroidSync, a Task on iOS), and a rider
        // opening the Hub is not.
        RiderTotals.refreshIfStale()
    }

    /** The documents an older server omits from its response. Absent leaves
     *  the local copy untouched. Places are merged against [uploadedPlaces], the
     *  JSON that went up, so an edit made meanwhile survives (#1296). Titles are merged rather than replaced, so a
     *  rename made while the round trip was in flight is not overwritten; the
     *  fog-sharing choice is skipped for the same reason. Routes only when they
     *  went up ([uploadedRoutes] non-null): an unreadable local file sent none,
     *  and the server's copy must not be written over it. */
    private fun writeBackOptional(
        merged: JsonObject,
        fogEditsAtUpload: Int,
        uploadedPlaces: String,
        uploadedRoutes: List<SavedRoute>?,
    ) {
        merged.optArray("savedPlaces")?.let { SavedPlaces.replaceFromServer(it.string(), uploadedPlaces) }
        if (uploadedRoutes != null) {
            // Before the routes, as for trips: a route deleted elsewhere is
            // dropped by replaceFromServer's tombstone filter (#910).
            RouteStore.addTombstones(deletedRouteIds(merged))
            merged.optArray("savedRoutes")?.let { RouteStore.replaceFromServer(it, uploadedRoutes) }
        }
        merged.optArray("tripTitles")?.let { TripTitleStore.mergeFromServer(TripTitleStore.fromServer(it)) }
        val serverFog = (merged["shareFog"] as? JsonPrimitive)?.booleanOrNull
        shareFogFromServer(serverFog, fogEditsAtUpload, Settings.shareFogEdits())
            ?.let(Settings::adoptServerShareFog)
    }

    /** Deletions the server has not seen yet. Without them its copy comes back
     *  in the merge and only this device's own tombstone filter hides it — every
     *  other device would resurrect the trip. */
    private fun JsonObjectBuilder.putTripDeletions() {
        put("deletedTripStartTimes", buildJsonArrayOfLongs(TripStore.deletedStartTimes()))
        put("deletedTripWindows", deletedTripWindows(TripStore.deletedWindows()))
    }

    /** The shortcuts and saved routes, and the ones removed here — the latter
     *  for the same reason as `deletedTripStartTimes`: without it the server's
     *  copy of a removed shortcut (#695) or route (#592) comes back in the
     *  merge. [routes] null (an unreadable routes file) leaves routes out. */
    private fun JsonObjectBuilder.putSavedPlaces(placesJson: String, routes: List<SavedRoute>?) {
        put("savedPlaces", jsonArrayOf(placesJson))
        put("deletedSavedPlaceIds", buildJsonArrayOfLongs(SavedPlaces.deletedIds()))
        if (routes == null) return
        put("savedRoutes", buildJsonArray { for (r in routes) add(r.toJson()) })
        put("deletedSavedRouteIds", buildJsonArrayOfLongs(RouteStore.deletedIds()))
    }

    /**
     * `shareFog` for the upload, or null to leave it out. The setting is the
     * account's, not this device's (#689): sending the local copy on every sync
     * let a device that never touched the toggle turn it back on after the
     * rider turned it off elsewhere, and a fresh install's default turn it off.
     * The server reads an absent field as "unchanged", never as off.
     */
    internal fun shareFogForUpload(pending: Boolean, value: Boolean): Boolean? = value.takeIf { pending }

    /**
     * The server's `shareFog` to adopt locally, or null to keep this device's:
     * when an older server left it out, or when the rider toggled since the
     * upload was built ([editsAtUpload] vs [editsNow]) — that choice is newer
     * than the response and goes up with the next sync.
     */
    internal fun shareFogFromServer(server: Boolean?, editsAtUpload: Int, editsNow: Int): Boolean? =
        server.takeIf { editsAtUpload == editsNow }

    /** The `deletedTripWindows` upload: how the server finds the trace of a
     *  deleted ride it holds no row for (#877). */
    internal fun deletedTripWindows(windows: Map<Long, Long>) = buildJsonArray {
        for ((start, end) in windows) {
            add(buildJsonObject {
                put("startTimeMs", start)
                put("endTimeMs", end)
            })
        }
    }

    /** The rides this rider deleted on any device, from the server's answer
     *  (#778). Empty from an older server that omits the field. */
    internal fun deletedTripStarts(merged: JsonObject): Set<Long> {
        val starts = merged.optArray("deletedTripStartTimes") ?: return emptySet()
        return starts.indices.mapNotNullTo(HashSet()) { i -> starts.optLong(i).takeIf { it > 0 } }
    }

    /** The saved routes this rider deleted on any device or in the web
     *  planner, from the server's answer (#910). Empty from an older server
     *  that omits the field. */
    internal fun deletedRouteIds(merged: JsonObject): Set<Long> {
        val ids = merged.optArray("deletedSavedRouteIds") ?: return emptySet()
        return ids.indices.mapNotNullTo(HashSet()) { i -> ids.optLong(i).takeIf { it != 0L } }
    }

    private fun tripsForUpload() = buildJsonArray {
        for (trip in jsonArrayOf(TripStore.rawJson()).objects()) add(tripForUpload(trip))
    }

    /**
     * One stored trip as uploaded: with `topSpeedKmh` alongside the
     * `topSpeedMps` this app records in, and always with `editedAtMs`.
     *
     * The server keeps a trip document opaque apart from a handful of fields the
     * read-only dashboard lists, and top speed is one of them — in km/h. Derived
     * here rather than written into the store so that trips recorded before this
     * build also arrive complete.
     *
     * `editedAtMs` is 0 for a trip stored before #486 added it. Sending it
     * anyway matters: the server lets a copy without the field overwrite, as an
     * older client's, which is the revert of another device's edit the stamp
     * exists to stop.
     */
    internal fun tripForUpload(trip: JsonObject) = buildJsonObject {
        trip.forEach { (key, value) -> put(key, value) }
        put("topSpeedKmh", trip.optDouble("topSpeedMps", 0.0) * 3.6)
        put("editedAtMs", trip.optLong("editedAtMs"))
    }
}

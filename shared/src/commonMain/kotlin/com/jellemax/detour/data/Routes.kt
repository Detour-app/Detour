package com.jellemax.detour.data

import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** An ordered waypoint in a planned route: a coordinate with an optional
 *  label picked up from a search result or a saved place. */
data class RouteStop(val at: LatLon, val name: String = "")

/** Where a [SavedRoute] came from. Stored by [name], so a value is never
 *  renamed — only added. */
enum class RouteOrigin {
    /** Built in the route editor, imported from a file, or shared by a friend. */
    PLANNED,

    /** A spin candidate the rider chose to keep (#588). Its [SavedRoute.stops]
     *  are the candidate's destination or loop waypoints; reopening it re-routes
     *  from them and never re-spins. */
    SPIN;

    companion object {
        /** Tolerant of unknown names: a route written by a newer build with an
         *  origin this one has never heard of still reads, as a planned one. */
        fun of(name: String?): RouteOrigin =
            entries.firstOrNull { it.name == name } ?: PLANNED
    }
}

/**
 * A route the user planned and chose to keep: the stops that define it, plus
 * the geometry GraphHopper returned for them, so it can be shown or resumed
 * without asking the routing server again on every open.
 */
data class SavedRoute(
    val id: Long,
    val name: String,
    val createdMs: Long,
    val mode: TravelMode,
    val stops: List<RouteStop>,
    /** Routed geometry. May be empty — never fetched yet, or an imported file
     *  that only carried waypoints — in which case callers re-route it. */
    val polyline: List<LatLon>,
    val distanceMeters: Double?,
    val timeMs: Long?,
    /** Username this route arrived from via sharing; blank for one of the
     *  user's own routes. */
    val sharedBy: String = "",
    val origin: RouteOrigin = RouteOrigin.PLANNED,
    /** When this route was last saved or renamed on any device (#910), so the
     *  server keeps the newest copy when the phone and the web planner both
     *  edit it. 0 for a route from a build that predates the stamp. */
    val editedAtMs: Long = 0,
)

/**
 * Encodes [SavedRoute] the same way for local storage, the sync-server
 * payload, and the JSON half of file import/export (see RouteGpx.kt for the
 * GPX half) — one shape, read by [routeFromJson].
 *
 * The polyline is a flat array of numbers `[lat, lon, lat, lon, ...]` rather
 * than one `{"lat":..,"lon":..}` object per point: a routed polyline is
 * commonly a few thousand points, and the object-per-point form would
 * roughly triple the file for information the fixed stride already carries.
 *
 * `origin` is written only when it isn't [RouteOrigin.PLANNED], so a planned
 * route keeps the exact bytes it had before the field existed. A build that
 * predates it ignores the key and still reads the route. `editedAtMs` is
 * written only when non-zero, for the same reason.
 */
fun SavedRoute.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("name", name)
    put("createdMs", createdMs)
    put("mode", mode.name)
    putJsonArray("stops") {
        for (s in stops) addJsonObject {
            put("lat", s.at.lat)
            put("lon", s.at.lon)
            if (s.name.isNotEmpty()) put("name", s.name)
        }
    }
    putJsonArray("polyline") {
        for (p in polyline) {
            add(p.lat)
            add(p.lon)
        }
    }
    distanceMeters?.let { put("distanceMeters", it) }
    timeMs?.let { put("timeMs", it) }
    if (sharedBy.isNotEmpty()) put("sharedBy", sharedBy)
    if (origin != RouteOrigin.PLANNED) put("origin", origin.name)
    if (editedAtMs != 0L) put("editedAtMs", editedAtMs)
}

/** Inverse of [SavedRoute.toJson]. Null for a route with fewer than two
 *  stops or with unparseable (NaN) coordinates — not enough to display or
 *  navigate, so it is better dropped than kept half-broken. */
fun routeFromJson(o: JsonObject): SavedRoute? {
    val stops = o.optArray("stops")?.objects().orEmpty().map { s ->
        RouteStop(LatLon(s.optDouble("lat"), s.optDouble("lon")), s.optString("name"))
    }
    if (stops.size < 2 || stops.any { it.at.lat.isNaN() || it.at.lon.isNaN() }) return null
    val flat = o.optArray("polyline") ?: JsonArrayEmpty
    val polyline = (0 until flat.size step 2).mapNotNull { i ->
        val lat = flat.optDouble(i)
        val lon = flat.optDouble(i + 1)
        if (lat.isNaN() || lon.isNaN()) null else LatLon(lat, lon)
    }
    return SavedRoute(
        id = o.optLong("id"),
        name = o.optString("name"),
        createdMs = o.optLong("createdMs"),
        mode = TravelMode.of(o.optString("mode")),
        stops = stops,
        polyline = polyline,
        distanceMeters = o.optDouble("distanceMeters").takeIf { !it.isNaN() },
        timeMs = if (o.has("timeMs")) o.optLong("timeMs") else null,
        sharedBy = o.optString("sharedBy"),
        origin = RouteOrigin.of(o.optString("origin")),
        editedAtMs = o.optLong("editedAtMs"),
    )
}

/**
 * Unlimited saved multi-stop routes, persisted as JSON in app-private
 * storage. Mirrors [SavedPlaces]: a [StateFlow] so the routes list and the
 * map both recompose the moment one is added, renamed or removed, loaded
 * once on first use.
 */
object RouteStore {

    private const val FILE_NAME = "routes.json"
    private const val DELETED_FILE_NAME = "deleted_routes.json"

    // internal, not private, for the same reason `loaded` below is — see
    // SavedPlaces._places for the full why: asserting on `loaded` alone leaves
    // the line that actually drops the previous rider's routes deletable with
    // the suite still green.
    internal val _routes = MutableStateFlow<List<SavedRoute>>(emptyList())
    val routes: StateFlow<List<SavedRoute>> = _routes
    // internal, not private, so the session-switch test can set it and watch
    // Auth.resetAccountScopedStores clear it again. See that function's doc.
    //
    // @Volatile because this latch became cross-thread when reset() gained a
    // caller: Auth.clear()/Auth.store() run it on an IO coroutine while
    // ensureLoaded() reads it on the main thread. Without it a thread may see
    // `true` against an already-emptied list, return early from ensureLoaded()
    // and let a mutation write that empty list over the file — the truncation
    // 332d493 fixed, reachable again through the cache instead of the guard.
    @Volatile
    internal var loaded = false

    /** Read from disk once; safe to call on every screen entry. */
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        _routes.value = read()
    }

    /** Drops this rider's routes so the next [ensureLoaded] reads the new
     *  account's file. See [SavedPlaces.reset] for why only the caching
     *  stores need one. */
    fun reset() {
        loaded = false
        _routes.value = emptyList()
    }

    /** Add a route (or replace in place if [route]'s id already exists),
     *  stamped as edited now, and persist. Every edit path (the route editor,
     *  a kept spin, a file import, a shared route) comes through here, so the
     *  stamp is set once rather than at each caller. */
    fun save(route: SavedRoute) {
        ensureLoaded() // a mutation can arrive before any screen has loaded the store —
        // e.g. saving straight from the map on a cold start — and without this,
        // _routes.value is still empty and write() below would wipe every
        // previously saved route instead of adding to them.
        write(routesWithSaved(_routes.value, route, nowMs()))
    }

    fun rename(id: Long, name: String) {
        ensureLoaded() // see save(): a rename can be the first call to touch the store.
        write(routesWithRenamed(_routes.value, id, name, nowMs()) ?: return)
    }

    /** Remove a route. Its id is also tombstoned, so the server's copy — the
     *  /sync merge returns the union — can't bring it back on the next sync.
     *  Same pattern as [SavedPlaces.remove]. */
    fun remove(id: Long) {
        ensureLoaded() // see save(): a remove can be the first call to touch the store.
        writeTombstones(tombstones() + id)
        write(_routes.value.filterNot { it.id == id })
    }

    fun byId(id: Long): SavedRoute? {
        ensureLoaded() // see save(): a lookup can be the first call to touch the store.
        return _routes.value.find { it.id == id }
    }

    /** The stored routes as uploaded to the sync server, or null when the
     *  file can't be read — then routes are left out of the sync both ways,
     *  rather than failing the whole sync or overwriting a file this build
     *  can't parse. Reads the file so it works even before any screen has
     *  triggered [ensureLoaded]. */
    fun forUpload(): List<SavedRoute>? =
        readOrNull()?.filter { it.id != 0L } // the server rejects a whole sync over one

    /** Ids removed on this device, uploaded with the sync payload so the
     *  server deletes its copy too. See [remove]. */
    fun deletedIds(): Set<Long> = tombstones()

    /** Routes deleted on another device or in the web planner, from the
     *  server's answer (#910). Tombstoned here like a local [remove], so the
     *  next [replaceFromServer] drops them, a copy edited here mid-sync
     *  included: a delete anywhere beats an edit anywhere. */
    fun addTombstones(ids: Set<Long>) {
        val known = tombstones()
        if (known.containsAll(ids)) return
        writeTombstones(known + ids)
    }

    /** Replace the local store with the server's merged array (the union it
     *  holds), so a reinstall restores every route on the first sync. See
     *  [mergeServerRoutes] for what survives from this device. */
    fun replaceFromServer(server: JsonArray, uploaded: List<SavedRoute>) {
        val incoming = try {
            server.objects().mapNotNull { routeFromJson(it) }
        } catch (e: Exception) {
            return // malformed payload: keep what we have
        }
        val local = readOrNull() ?: return // unreadable here: don't write over it
        write(mergeServerRoutes(incoming, uploaded, local, tombstones()))
        // A store nobody loaded yet reads back what was just written. Only now:
        // marked loaded before a write that fails, it would hold an empty list,
        // and the next edit would write that over the file (#1324).
        ensureLoaded()
    }

    /** The file first, so a write that throws (storage full) leaves [routes] as
     *  it was (#1324). Published only while [loaded]: a [reset] during the write
     *  means another account's list belongs there now. */
    private fun write(routes: List<SavedRoute>) {
        val array = buildJsonArray { for (r in routes) add(r.toJson()) }
        accountFile(FILE_NAME).writeText(array.string())
        if (loaded) _routes.value = routes
    }

    private fun tombstones(): Set<Long> {
        val f = accountFile(DELETED_FILE_NAME)
        if (!f.exists()) return emptySet()
        return try {
            decodeDeletedIds(f.readText())
        } catch (e: Exception) {
            emptySet()
        }
    }

    private fun writeTombstones(ids: Set<Long>) {
        accountFile(DELETED_FILE_NAME).writeText(encodeDeletedIds(ids))
    }

    private fun read(): List<SavedRoute> =
        readOrNull()?.sortedByDescending { it.createdMs } ?: emptyList()

    /** The file's routes, empty when there is no file, null when it can't be read. */
    private fun readOrNull(): List<SavedRoute>? {
        val f = accountFile(FILE_NAME)
        if (!f.exists()) return emptyList()
        return try {
            jsonArrayOf(f.readText()).objects().mapNotNull { routeFromJson(it) }
        } catch (e: Exception) {
            null
        }
    }
}

/** [routes] with [route] added, or replacing the one with its id, stamped
 *  [nowMs]. Newest first. Pure half of [RouteStore.save]. */
internal fun routesWithSaved(routes: List<SavedRoute>, route: SavedRoute, nowMs: Long): List<SavedRoute> =
    (routes.filterNot { it.id == route.id } + route.copy(editedAtMs = nowMs))
        .sortedByDescending { it.createdMs }

/** [routes] with route [id] renamed to [name] (trimmed) and stamped [nowMs],
 *  or null for a blank name, which changes nothing. Pure half of
 *  [RouteStore.rename]. */
internal fun routesWithRenamed(routes: List<SavedRoute>, id: Long, name: String, nowMs: Long): List<SavedRoute>? {
    val cleaned = name.trim().ifEmpty { return null }
    return routes.map { if (it.id == id) it.copy(name = cleaned, editedAtMs = nowMs) else it }
        .sortedByDescending { it.createdMs }
}

/**
 * The routes to store after a sync: the server's union [server], minus the
 * ids removed on this device ([deletedIds] — a server that predates the
 * delete field, or another device re-uploading its copy, still returns them),
 * with this device's copy winning for each route saved or edited while the
 * request was out — any [local] route that differs from what was [uploaded].
 * Without that, a route saved mid-sync would vanish (#693's rule, here for
 * routes). Newest first, as the store keeps them. Pure, so it is testable
 * without the store's files.
 */
internal fun mergeServerRoutes(
    server: List<SavedRoute>,
    uploaded: List<SavedRoute>,
    local: List<SavedRoute>,
    deletedIds: Set<Long>,
): List<SavedRoute> {
    val uploadedById = uploaded.associateBy { it.id }
    val changedHere = local.filter { uploadedById[it.id] != it }.associateBy { it.id }
    val merged = server.associateBy { it.id } + changedHere
    return merged.values.filterNot { it.id in deletedIds }.sortedByDescending { it.createdMs }
}

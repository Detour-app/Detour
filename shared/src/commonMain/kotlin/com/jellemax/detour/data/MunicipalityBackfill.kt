package com.jellemax.detour.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Rebuilds `municipalities.json` from the rider's trace history after the
 * boundary cache is lost — a reinstall, a data clear, a corrupt file (#1165).
 *
 * [MunicipalityStore] only learns boundaries live, from the fixes of a ride in
 * progress, so a lost cache used to stay lost for everywhere the rider does not
 * ride again: coverage and the visited count shrank to what was re-driven. A
 * pass walks the stored trace once, looks up each ~2 km bucket no known
 * boundary covers, and stores what the server names.
 *
 * Whether a pass is due is kept in an account-scoped marker holding the
 * boundary count a completed pass ended with, raised by later triggers as live
 * discovery adds boundaries; see [isDue] for why it is a count. No in-memory
 * state beyond the single-flight lock, so [Auth.resetAccountScopedStores] has
 * nothing to clear here.
 *
 * Picks no dispatcher (architecture.md §2.1); [run] reads the trace file and
 * walks every point, so callers run it off the main thread.
 */
object MunicipalityBackfill {

    private const val FILE_NAME = "municipality-backfill.json"

    /** Gap between two lookups. `/api/municipality` sits behind the global
     *  per-IP limiter only (400 burst, 15/s sustained), shared with everything
     *  else the phone sends; 4/s leaves most of it to the rest of the app. */
    internal const val BACKFILL_SPACING_MS = 250L

    private val running = Mutex()

    /**
     * One pass, when [isDue]. Returns true only when the pass ran to the end
     * and added at least one boundary — the caller's cue to sync once more so
     * the server sees the grown count. A pass that stopped early (network
     * failure, session moved) returns false and writes no marker, so the next
     * trigger starts it again; a trigger while a pass runs returns false at
     * once. [MunicipalityStore.resolve]'s file write can throw.
     */
    @Throws(Exception::class)
    suspend fun run(): Boolean {
        if (!running.tryLock()) return false
        try {
            return pass()
        } finally {
            running.unlock()
        }
    }

    private suspend fun pass(): Boolean {
        if (RoutingServer.municipalityBase(RoutingServer.loadCustom()).isBlank()) return false
        val epoch = Auth.sessionEpoch.value
        val boundaries = MunicipalityStore.load().size
        val marker = readMarker()
        if (!isDue(boundaries, marker)) {
            // Ratchet the marker up to what live discovery has learned since,
            // or losing those boundaries would not count as a loss.
            if (marker != null && boundaries > marker) writeMarker(boundaries)
            return false
        }

        var added = false
        var first = true
        for (p in candidates(TraceStore.loadAll().flatten(), MunicipalityStore.load())) {
            // A boundary found earlier in this pass may already cover it.
            if (MunicipalityStore.load().any { it.contains(p) }) continue
            if (!first) delay(BACKFILL_SPACING_MS)
            first = false
            // resolve() captures its own epoch, so check the pass's here: after
            // a sign-out the next lookup would file this rider's point under
            // the next rider's municipalities.json.
            if (epoch != Auth.sessionEpoch.value) return false
            when (MunicipalityStore.resolve(p)) {
                MunicipalityStore.Lookup.ADDED -> added = true
                MunicipalityStore.Lookup.FAILED, MunicipalityStore.Lookup.STALE -> return false
                MunicipalityStore.Lookup.KNOWN, MunicipalityStore.Lookup.MISS -> Unit
            }
        }

        // Same capture as resolve: a sign-out after the last lookup must not
        // stamp the next rider's marker.
        if (epoch != Auth.sessionEpoch.value) return false
        writeMarker(MunicipalityStore.load().size)
        VisitedMunicipalities.record(Coverage.compute())
        return added
    }

    /**
     * Whether a pass should run: never completed in this account dir, or the
     * cache holds fewer boundaries than the last completed pass left it with.
     *
     * A count, not "a visited id is missing from the cache": a merged or
     * re-imported municipality comes back under a new OSM id and the old one
     * never resolves again, so that test would stay true and rerun every sync.
     */
    internal fun isDue(boundaries: Int, markerBoundaries: Int?): Boolean =
        markerBoundaries == null || boundaries < markerBoundaries

    /**
     * The lookups a pass makes, before any of them: for each
     * [MunicipalityStore.missKey] bucket, the first of [points] that none of
     * [known] contains. One per bucket at most, so the request count follows
     * the area ridden, not the length of the trace.
     */
    internal fun candidates(points: List<LatLon>, known: List<Municipality>): List<LatLon> {
        val taken = HashSet<Long>()
        val out = ArrayList<LatLon>()
        for (p in points) {
            val key = MunicipalityStore.missKey(p)
            if (key !in taken && known.none { it.contains(p) }) {
                taken.add(key)
                out.add(p)
            }
        }
        return out
    }

    private fun readMarker(): Int? {
        val f = accountFile(FILE_NAME)
        if (!f.exists()) return null
        return try {
            jsonObjectOf(f.readText()).optInt("boundaries", -1).takeIf { it >= 0 }
        } catch (e: Exception) {
            null // unreadable marker: run again rather than never
        }
    }

    private fun writeMarker(boundaries: Int) {
        accountFile(FILE_NAME).writeText(buildJsonObject { put("boundaries", boundaries) }.string())
    }
}

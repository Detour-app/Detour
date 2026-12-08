package com.jellemax.detour.data

import kotlin.concurrent.Volatile
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/**
 * Every municipality this rider has explored at least one cell of, kept as an
 * append-only record (#1164).
 *
 * The count used to be re-derived from [Coverage.compute] on every call, which
 * only sees the boundaries [MunicipalityStore] currently holds. When
 * `municipalities.json` is corrupt or rebuilt that list shrinks, and the badge
 * count went down with it. This keeps the ids once seen, so the count can only
 * grow. It does not survive a reinstall or a data clear — nothing in the
 * account dir does; that is the backfill sub-issue of #1145.
 *
 * Non-suspending, because [BadgeStore.stats] is and Swift calls that straight
 * through. Memoised, and the file is written only when the set grows, so
 * opening a screen is not a disk write.
 */
object VisitedMunicipalities {

    private const val FILE_NAME = "visited-municipalities.json"

    /**
     * Id to name. Null until first read, so "not loaded" and "none visited"
     * stay distinct. Replaced wholesale, never mutated — the same reason
     * [MunicipalityStore.misses] is.
     *
     * internal, not private, so the session-switch test can set it and watch
     * [Auth.resetAccountScopedStores] clear it again.
     */
    @Volatile internal var memo: Map<Long, String>? = null

    /**
     * Adds every entry of [coverage] with an explored cell and returns how many
     * municipalities this rider has visited in total.
     *
     * The read-union-write is not locked: commonMain has no non-suspending lock
     * and this must stay non-suspending. Two racing calls can each write their
     * own union and one id can lose. That heals itself, because coverage is
     * derived from the trace and the next call re-adds any id still in it.
     */
    fun record(coverage: List<Coverage.Entry>): Int {
        val epoch = Auth.sessionEpoch.value
        val known = memo ?: load().also { memo = it }
        val grown = union(known, coverage) ?: return known.size
        // A session move between the read and here would write this rider's
        // ids into the next rider's file. Same capture as discoverQuietly.
        if (epoch != Auth.sessionEpoch.value) return grown.size
        try {
            save(grown)
            memo = grown
        } catch (e: Exception) {
            // inline: a badge count is not worth an error surface. The memo is
            // left as it was, so the next call retries the write.
        }
        return grown.size
    }

    /** Drops the in-memory copy; the next [record] reads the current rider's
     *  file. */
    fun reset() {
        memo = null
    }

    /**
     * [known] plus every explored entry of [coverage], or null when nothing is
     * new — the pure half of [record], so commonTest can call it with literals.
     */
    internal fun union(known: Map<Long, String>, coverage: List<Coverage.Entry>): Map<Long, String>? {
        val fresh = coverage.filter { it.exploredCells > 0 && it.municipalityId !in known }
        if (fresh.isEmpty()) return null
        return known + fresh.associate { it.municipalityId to it.name }
    }

    private fun load(): Map<Long, String> {
        val f = accountFile(FILE_NAME)
        if (!f.exists()) return emptyMap()
        return try {
            jsonArrayOf(f.readText()).objects().associate { it.optLong("id") to it.optString("name") }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun save(all: Map<Long, String>) {
        val array = buildJsonArray {
            for ((id, name) in all) addJsonObject {
                put("id", id)
                put("name", name)
            }
        }
        accountFile(FILE_NAME).writeText(array.string())
    }
}

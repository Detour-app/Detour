package com.jellemax.detour.data

import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import okio.IOException

/**
 * "Kerkstraat, Gent" for each saved place, so the Saved places list can say
 * where a place is instead of printing its coordinates (#1155).
 *
 * Local-only on purpose: the label is not a field of [SavedPlace], because
 * `saved_places.json` is what [SavedPlaces.rawJson] uploads and the backend's
 * `SavedPlacePayload` has no such field. A cache of its own file leaves that
 * contract alone, and it can always be rebuilt — a lost file costs one reverse
 * lookup per place the next time the list opens.
 *
 * Filled two ways: [put] when a place is saved from a search result (the
 * result already carries its name, so no lookup), and [fill] for every place
 * that has none yet — places saved before this cache existed, a dropped pin,
 * places synced down from another device. A failed lookup stores nothing, so
 * the row keeps its coordinates and the next opening of the list tries again.
 */
object SavedPlaceLabels {

    private const val FILE_NAME = "saved_place_labels.json"

    // internal for the session-switch test, the same as SavedPlaces._places;
    // the backing-property name is what detekt objects to (see FeatureFlags).
    @Suppress("ObjectPropertyNaming")
    internal val _labels = MutableStateFlow<Map<Long, String>>(emptyMap())
    val labels: StateFlow<Map<Long, String>> = _labels

    // @Volatile for the reason SavedPlaces.loaded is: reset() runs on an IO
    // coroutine on a session change while the screen reads this on another.
    @Volatile
    internal var loaded = false

    /** Read from disk once; blocks on disk, so the caller picks the thread. */
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        _labels.value = read()
    }

    /** Drops this rider's labels so the next [ensureLoaded] reads the new account's file. */
    fun reset() {
        loaded = false
        _labels.value = emptyMap()
    }

    /** Store the label for a place just saved from a search hit named [fullName]. */
    fun put(id: Long, fullName: String) {
        ensureLoaded()
        val label = shortPlaceLabel(fullName) ?: return
        write { it + (id to label) }
    }

    /**
     * Reverse-geocode every place in [places] that has no label yet, one at a
     * time, persisting each as it lands; labels of places no longer in
     * [places] are dropped. Network I/O through [reverse]: the caller picks
     * the dispatcher. Stops early when a session change [reset] the cache
     * underneath it, so the previous rider's places are not written into the
     * next rider's file.
     */
    suspend fun fill(places: List<SavedPlace>, reverse: suspend (LatLon) -> String?) {
        ensureLoaded()
        val ids = places.map { it.id }.toSet()
        if (_labels.value.keys.any { it !in ids }) write { all -> all.filterKeys { it in ids } }
        for (p in places.filter { it.id !in _labels.value }) {
            val label = reverse(p.location)?.let(::shortPlaceLabel)
            if (!loaded) return
            if (label != null) write { it + (p.id to label) }
        }
    }

    // A transform, not a finished map: put() runs on the main thread while
    // fill() runs on IO, and a map built from a stale read would drop the
    // other's label.
    private fun write(change: (Map<Long, String>) -> Map<Long, String>) {
        val labels = _labels.updateAndGet(change)
        try {
            accountFile(FILE_NAME).writeText(encodePlaceLabels(labels))
        } catch (e: IOException) {
            // inline: a cache the next fill rebuilds; the label still shows until then (#1324).
        }
    }

    private fun read(): Map<Long, String> {
        val f = accountFile(FILE_NAME)
        if (!f.exists()) return emptyMap()
        return try {
            decodePlaceLabels(f.readText())
        } catch (e: Exception) {
            emptyMap() // a corrupt cache is rebuilt by the next fill
        }
    }
}

/**
 * A geocoder name — "primary, locality, country", see `Geocoder.label` —
 * without its country: "Kerkstraat 5, Gent". A two-part name is kept whole,
 * because it may be "street, town" with no country rather than "town,
 * country". Null for a blank name.
 */
fun shortPlaceLabel(fullName: String): String? {
    val parts = fullName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    return (if (parts.size >= 3) parts.take(2) else parts).joinToString(", ")
}

/** saved_place_labels.json: an array of `{id, label}`. */
internal fun encodePlaceLabels(labels: Map<Long, String>): String =
    buildJsonArray {
        for ((id, label) in labels) addJsonObject {
            put("id", id)
            put("label", label)
        }
    }.string()

/** Rows without a label are skipped. Throws only on malformed JSON. */
internal fun decodePlaceLabels(json: String): Map<Long, String> =
    jsonArrayOf(json).objects()
        .mapNotNull { o -> o.optString("label").takeIf { it.isNotBlank() }?.let { o.optLong("id") to it } }
        .toMap()

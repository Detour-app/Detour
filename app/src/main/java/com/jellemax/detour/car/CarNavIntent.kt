package com.jellemax.detour.car

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.car.app.CarContext
import com.jellemax.detour.data.LatLon
import java.net.URLDecoder

/** Where a navigation intent asked to go: a point, or words to search for. */
internal sealed interface CarNavTarget {
    /** [startNow] is false when the sender asked to see the route, not to drive it. */
    data class Place(val at: LatLon, val label: String?, val startNow: Boolean = true) : CarNavTarget
    data class Query(val text: String) : CarNavTarget
}

/**
 * Reads the destination out of a [androidx.car.app.CarContext.ACTION_NAVIGATE]
 * intent's data — what the host sends when the driver says "Navigate to X" or
 * another car app hands off a destination. Google's Play review for Android
 * Auto checks exactly this: the app has to answer with search results or a
 * route, not ignore it.
 *
 * Two schemes reach a navigation app:
 *  - `geo:` ([RFC 5870] plus Android's `?q=`): `geo:51.0,4.4`,
 *    `geo:0,0?q=51.0,4.4(Label)`, `geo:0,0?q=Grote+Markt+Antwerpen`.
 *  - `google.navigation:q=…`, which the assistant and Maps links still use.
 *
 * Works on the raw string rather than [android.net.Uri] so it runs in a plain
 * JVM unit test.
 */
internal object CarNavIntent {

    /** How long after our own handoff an incoming navigation intent is taken
     *  to be that handoff coming back, rather than a new request. */
    private const val OWN_HANDOFF_ECHO_MS = 10_000L

    @Volatile
    private var handedOffAtMs: Long = Long.MIN_VALUE / 2

    @Volatile
    private var handedOffTo: LatLon? = null

    /**
     * Hands [dest] to whatever navigation app the head unit picks — the
     * fallback when our own route has no turn data. Since this app now answers
     * navigation intents itself, the host may pick us; [isOwnEcho] lets the
     * session drop that echo instead of looping.
     */
    fun handOff(carContext: CarContext, dest: LatLon) {
        handedOffTo = dest
        handedOffAtMs = SystemClock.elapsedRealtime()
        val uri = Uri.parse("geo:${dest.lat},${dest.lon}?q=${dest.lat},${dest.lon}")
        carContext.startCarApp(Intent(CarContext.ACTION_NAVIGATE, uri))
    }

    /** True when [target] is the place [handOff] just sent, delivered back to
     *  us. Another place inside the window is a new request and is taken. */
    fun isOwnEcho(target: CarNavTarget): Boolean =
        target is CarNavTarget.Place && target.at == handedOffTo &&
            SystemClock.elapsedRealtime() - handedOffAtMs < OWN_HANDOFF_ECHO_MS

    private val coords = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*(?:\((.*)\))?\s*$""")

    fun parse(data: String?): CarNavTarget? {
        if (data.isNullOrBlank()) return null
        val colon = data.indexOf(':')
        if (colon <= 0) return null
        val scheme = data.substring(0, colon).lowercase()
        val rest = data.substring(colon + 1).removePrefix("//")
        val params = parseParams(rest.substringAfter('?', if (scheme == "geo") "" else rest))
        val target = when (scheme) {
            "geo" -> parseGeo(rest)
            "google.navigation" -> target(params["q"] ?: params["ll"], path = null)
            else -> null
        }
        // `intent=directions` shows the route, and `add_a_stop` must not swap
        // the drive for another one unasked; absent or `navigation` starts.
        val startNow = (params["intent"] ?: "navigation") == "navigation"
        return if (target is CarNavTarget.Place) target.copy(startNow = startNow) else target
    }

    private fun parseGeo(rest: String): CarNavTarget? {
        val q = rest.indexOf('?')
        val path = (if (q < 0) rest else rest.substring(0, q)).substringBefore(';')
        val params = if (q < 0) emptyMap() else parseParams(rest.substring(q + 1))
        return target(params["q"], point(path))
    }

    /** [q] wins when it is coordinates or words; [path] is the fallback, with
     *  [q] as its label when [q] is words and [path] is a real point. */
    private fun target(q: String?, path: LatLon?): CarNavTarget? {
        val query = q?.trim().orEmpty()
        if (query.isNotEmpty()) {
            coords.matchEntire(query)?.let { m ->
                val at = point(m.groupValues[1], m.groupValues[2]) ?: return null
                return CarNavTarget.Place(at, m.groupValues[3].trim().ifEmpty { null })
            }
            if (path != null) return CarNavTarget.Place(path, query)
            return CarNavTarget.Query(query)
        }
        return path?.let { CarNavTarget.Place(it, null) }
    }

    /** A usable point from `lat,lon`; `0,0` is the "no point, see q" filler. */
    private fun point(path: String): LatLon? {
        val parts = path.split(',')
        if (parts.size < 2) return null
        return point(parts[0], parts[1])
    }

    private fun point(latText: String, lonText: String): LatLon? {
        val lat = latText.trim().toDoubleOrNull() ?: return null
        val lon = lonText.trim().toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        return LatLon(lat, lon)
    }

    private fun parseParams(query: String): Map<String, String> =
        query.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val value = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }
                .getOrElse { pair.substring(eq + 1) }
            pair.substring(0, eq).lowercase() to value
        }.toMap()
}

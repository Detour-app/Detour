package com.jellemax.detour.ble

import android.util.Log
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.Settings
import com.jellemax.detour.drive.Minimap
import com.jellemax.detour.drive.MinimapTracker
import com.jellemax.detour.drive.RoadTypeTracker
import com.jellemax.detour.tracking.Fix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "MinimapFeed"

/**
 * Feeds the external display's minimap (#1230), one frame per GPS fix. Driven by the tracking
 * service rather than the map screen, so the board keeps its map with the phone locked.
 *
 * Everything but the encode and the fetch runs on main, where fixes arrive, so [state] and the
 * jobs need no lock.
 *
 * In `app/` because it launches on `Dispatchers` and sends through [BleNavServer]; the rules
 * (when to fetch, heading, radius, wire format) are [MinimapTracker]'s and [Minimap]'s.
 */
internal object MinimapFeed {

    /** The line to draw on top of the roads, null for none. Set by the map screen, and a
     *  previewed route counts. */
    @Volatile var route: List<LatLon>? = null

    private var state = MinimapTracker.State()
    private var fetchJob: Job? = null
    private var frameJob: Job? = null
    /** Whether anything has been fed since the last [reset]. */
    private var feeding = false

    /** What the feed talks to; the defaults are the real ones, a test passes its own. */
    class Link(
        val wanted: () -> Boolean = { Settings.externalDisplayEnabled.value && BleNavServer.hasMapSubscriber() },
        val fetchWays: suspend (LatLon) -> List<RoadTypeTracker.ClassifiedWay>? = {
            RoadTypeTracker.fetchWays(it, MinimapTracker.FETCH_RADIUS_M)
        },
        val send: (ByteArray) -> Unit = {
            Log.d(TAG, "frame ${it.size} B")
            BleNavServer.sendMap(it)
        },
        val forget: () -> Unit = BleNavServer::forgetMap,
        val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    )

    private val bleLink by lazy { Link() }

    fun onFix(fix: Fix, scope: CoroutineScope) = onFix(fix, scope, bleLink)

    internal fun onFix(fix: Fix, scope: CoroutineScope, link: Link) {
        if (!link.wanted()) {
            if (feeding) reset(link)
            return
        }
        feeding = true
        val here = LatLon(fix.lat, fix.lon)
        state = MinimapTracker.onFix(state, fix.bearingDeg?.toDouble(), fix.speedMps)
        fetchIfNeeded(here, fix.elapsedRealtimeMs, scope, link)

        val drawn = state
        val line = route
        // A batch of fixes arrives in one go: only the newest is worth a frame.
        frameJob?.cancel()
        frameJob = scope.launch(link.main) {
            val frame = withContext(Dispatchers.Default) {
                val radius = MinimapTracker.radiusFor(fix.speedMps)
                Minimap.encode(here, drawn.headingDeg, radius, MinimapTracker.lines(drawn, line))
            }
            link.send(frame)
        }
    }

    private fun fetchIfNeeded(here: LatLon, nowMs: Long, scope: CoroutineScope, link: Link) {
        if (fetchJob?.isActive == true || !MinimapTracker.needsWays(state, here, nowMs)) return
        state = MinimapTracker.fetchStarted(state, nowMs)
        fetchJob = scope.launch(link.main) {
            // getOrNull, not an empty list: null is "failed, retry", empty is "no roads here".
            val ways = runCatching { withContext(Dispatchers.IO) { link.fetchWays(here) } }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            state = MinimapTracker.withWays(state, ways, here)
        }
    }

    /** Nobody is watching and the rider has moved on, so neither the roads nor the frame
     *  replayed on subscribe may survive to the next connection. [route] is the screen's. */
    private fun reset(link: Link) {
        fetchJob?.cancel()
        frameJob?.cancel()
        state = MinimapTracker.State()
        feeding = false
        link.forget()
    }
}

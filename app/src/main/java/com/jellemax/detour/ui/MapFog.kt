package com.jellemax.detour.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.data.FriendFog
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TraceStore
import com.jellemax.detour.tracking.Fix
import com.jellemax.detour.tracking.TripTrackingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fog of war on the map: the stored, friends' and live traces it reveals, and
 * the two effects that hand them to [FogView]. `fogEnabled` and `darkTheme`
 * stay collected in MapScreen, which reads them elsewhere too.
 */
@Composable
internal fun MapFog(
    s: MapScreenState,
    fogView: FogView,
    fogEnabled: Boolean,
    darkTheme: Boolean,
    liveFix: Fix?,
) {
    // Read inside LaunchedEffect(liveTrace, s.myLocation) without being one of
    // its keys, so a plain parameter would freeze at the value it launched with.
    val liveFix by rememberUpdatedState(liveFix)
    // Stored traces reload on every store write; the live trace and fix come
    // straight from the tracking service, so fog and position update in real
    // time instead of only when a trip is saved.
    //
    // Loaded off the main thread: reading + JSON-decoding traces.jsonl inside a
    // remember{} ran during composition and stalled the first frame — this is
    // the app's default landing screen, so that stall was the app's cold start.
    // Empty until the read lands; the fog effect below just redraws when it does.
    val storeVersion by TraceStore.version.collectAsStateWithLifecycle()
    val traces by produceState(initialValue = emptyList<List<LatLon>>(), storeVersion) {
        value = withContext(Dispatchers.IO) { TraceStore.loadAll() }
    }
    // Friends' territory, unioned into the same fog. Empty unless both sides
    // opted in; the overlay can't tell whose trace is whose, and neither can we.
    val shareFog by Settings.shareFog.collectAsStateWithLifecycle()
    val friendTraceSource by FriendFog.traces.collectAsStateWithLifecycle()
    val friendTraces = friendTraceSource
    val liveTrace by TripTrackingService.liveTrace.collectAsStateWithLifecycle()

    // Re-fetch when sharing is switched on, and drop what we hold the moment it
    // is switched off — a stale union would keep revealing a friend's roads.
    LaunchedEffect(shareFog) {
        if (shareFog) withContext(Dispatchers.IO) { FriendFog.refresh() }
        else FriendFog.clear()
    }
    val fogRadius by Settings.fogRadiusMeters.collectAsStateWithLifecycle()

    // Fog-of-war, fed in two effects on purpose: stored traces change rarely
    // but cost a full re-decimation to assign, while the live fix and trace
    // arrive every second — one combined effect re-paid the decimation on
    // every GPS fix.
    LaunchedEffect(fogEnabled, fogRadius, traces, friendTraces, darkTheme) {
        fogView.active = fogEnabled
        fogView.traces = traces + friendTraces
        fogView.corridorMeters = fogRadius
        fogView.darkTheme = darkTheme
        fogView.invalidate()
    }
    // The trace polyline genuinely changes once per fix, so it belongs here. The
    // reveal centre does not: the marker loop sets it per frame from the same
    // interpolated position the dot is drawn at, so the hole and the dot agree
    // rather than the hole trailing by the prediction lead.
    //
    // It is still set here when there is no fix, because myLocation has a second
    // writer — the one-shot last-known-location fetch in MapScreen that centres the map
    // at startup — and the fog needs a centre in the window before the first fix
    // arrives. Once fixes are flowing the loop owns it.
    LaunchedEffect(liveTrace, s.myLocation) {
        fogView.liveTrace = liveTrace
        if (liveFix == null) fogView.currentLocation = s.myLocation
        fogView.invalidate()
    }
}

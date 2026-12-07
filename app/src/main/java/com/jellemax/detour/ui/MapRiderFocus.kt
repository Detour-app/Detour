package com.jellemax.detour.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.jellemax.detour.R
import com.jellemax.detour.data.GroupMember
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.handleFor
import com.jellemax.detour.drive.FriendPosition
import com.jellemax.detour.map.CameraAuthority
import com.jellemax.detour.presentation.RiderCardState
import com.jellemax.detour.presentation.riderCardStateFrom
import kotlinx.coroutines.delay
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap

/** How long a rider-focus request (#294) waits for a position before giving
 *  up. Circle fixes poll on the order of [CIRCLE_FIX_POLL_MS]; a convoy peer
 *  update arrives sooner, over the live relay. Long enough to survive one
 *  circle poll cycle landing just after the tap, short enough that a rider
 *  who genuinely has no position on the map (stopped sharing between the tap
 *  and arriving here) gets an answer rather than a card that never opens. */
private const val RIDER_FRAME_TIMEOUT_MS = 20_000L

/**
 * Rider focus from MapScreen: the card a tapped rider opens (#156), closed
 * when its rider is gone or on Back. Call it where MapScreen did, after the
 * candidates' BackHandler, so Back closes the card before the candidates.
 */
@Composable
internal fun riderCardFor(
    s: MapScreenState,
    convoyPeers: Map<RiderId, FriendPosition>,
    activeConvoyMembers: List<GroupMember>,
): RiderCardState? {
    // The card a tapped rider marker opens (#156). Only the id lives in state;
    // the contents are re-derived here from the live convoy-peer and circle-fix
    // collections every recomposition, so a fresh position frame updates an
    // open card in place — and a convoy peer past its expiry arrives with
    // RiderCardState.stale set. A tapped id in neither collection any more (the
    // peer left, the circle stopped sharing) closes the card.
    val riderCard: RiderCardState? = s.tappedRider?.let { id ->
        val nowMs = System.currentTimeMillis()
        val sep = Settings.decimalSeparatorChar()
        val peer = convoyPeers[id]
        when {
            peer != null -> riderCardStateFrom(
                handle = activeConvoyMembers.handleFor(id),
                riderLocation = LatLon(peer.lat, peer.lon),
                headingDeg = peer.headingDeg,
                speedKmh = peer.speedKmh,
                fixTsMs = peer.tsMs,
                expiresAtMs = peer.expiresAtMs,
                ownLocation = s.myLocation,
                nowMs = nowMs,
                sep = sep,
                vehicleName = peer.vehicleName,
            )
            else -> s.circleFixes.firstOrNull { it.fix.riderId == id }?.let { m ->
                riderCardStateFrom(
                    handle = m.username,
                    riderLocation = LatLon(m.fix.lat, m.fix.lon),
                    headingDeg = null,
                    speedKmh = null,
                    fixTsMs = m.fix.tsMs,
                    expiresAtMs = null,
                    ownLocation = s.myLocation,
                    nowMs = nowMs,
                    sep = sep,
                )
            }
        }
    }
    LaunchedEffect(s.tappedRider, riderCard == null) {
        if (s.tappedRider != null && riderCard == null) s.tappedRider = null
    }
    BackHandler(enabled = s.tappedRider != null) { s.tappedRider = null }
    return riderCard
}

/**
 * The other half of rider focus: a rider asked for by name (#294) is framed and
 * their card opened once a position for them arrives, or given up on after
 * [RIDER_FRAME_TIMEOUT_MS]. Both effects keep the key lists they had in MapScreen.
 */
@Composable
internal fun MapRiderFrameRequest(
    s: MapScreenState,
    convoyPeers: Map<RiderId, FriendPosition>,
    mapLibreMap: MapLibreMap?,
) {
    val context = LocalContext.current

    // A rider asked for by name (#294): frame their position and open the
    // same card #156 opens for a marker tap, the moment it appears in either
    // live collection. Keyed on both so a fix arriving from either source
    // resolves the request — a circle member polled in, or (in principle,
    // once a convoy peer can be asked for by name too) a live peer relayed
    // in. No coroutine-local accumulator here (§3 of the state-hazards
    // skill): every run re-derives the position fresh, so re-keying on a new
    // poll costs nothing to lose.
    LaunchedEffect(s.pendingRiderFrame, s.circleFixes, convoyPeers, mapLibreMap) {
        val pending = s.pendingRiderFrame ?: return@LaunchedEffect
        val position = convoyPeers[pending.riderId]?.let { LatLon(it.lat, it.lon) }
            ?: s.circleFixes.firstOrNull { it.fix.riderId == pending.riderId }
                ?.let { LatLon(it.fix.lat, it.fix.lon) }
            ?: return@LaunchedEffect
        s.tappedRider = pending.riderId
        s.pendingRiderFrame = null
        RiderFocusHolder.clear(pending)
        // Parks the camera exactly as a picked destination does (#294's own
        // AC): it does not fight follow mode, and panning away afterwards
        // does not snap back.
        s.camAuthority = CameraAuthority.reduce(
            s.camAuthority,
            CameraAuthority.Action.DestinationFramed(System.currentTimeMillis()),
        )
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(position.lat, position.lon), 15.0), 800,
        )
    }
    // The give-up half of the same request: keyed on the whole request, not
    // just the id, so a second tap on the same still-pending rider restarts
    // the clock rather than being silently absorbed into the first one's —
    // and per §1 of the state-hazards skill, this is also what cancels the
    // timer the instant the request above resolves (the key goes to null).
    LaunchedEffect(s.pendingRiderFrame) {
        val pending = s.pendingRiderFrame ?: return@LaunchedEffect
        delay(RIDER_FRAME_TIMEOUT_MS)
        if (s.pendingRiderFrame == pending) {
            s.pendingRiderFrame = null
            RiderFocusHolder.clear(pending)
            s.error = context.getString(R.string.map_rider_not_found, pending.displayName)
        }
    }
}

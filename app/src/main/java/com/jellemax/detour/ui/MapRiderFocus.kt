package com.jellemax.detour.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.jellemax.detour.data.GroupMember
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.handleFor
import com.jellemax.detour.drive.FriendPosition
import com.jellemax.detour.presentation.RiderCardState
import com.jellemax.detour.presentation.riderCardStateFrom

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

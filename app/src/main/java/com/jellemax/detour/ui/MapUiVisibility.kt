package com.jellemax.detour.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.jellemax.detour.audio.PushToTalk
import com.jellemax.detour.tracking.MapSurface
import com.jellemax.detour.tracking.TripTrackingService

/** Tells the tracker whether the phone map is on screen, for the life of the map. */
@Composable
internal fun MapUiVisibility() {
    val context = LocalContext.current
    // Tell the tracker the map is being looked at, so it drops its battery-saving
    // batched fixes for navigation-grade ones while we're here. Tied to the
    // lifecycle, not to the composition: backgrounding the app keeps the map
    // composed, and a phone in a pocket must not hold a 1 Hz GPS request open.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> TripTrackingService.setUiVisible(context, MapSurface.PHONE, true)
                // Belt-and-braces for push-to-talk: the button's own
                // awaitRelease() releases the mic on a normal press-and-let-go,
                // but backgrounding mid-press (e.g. an incoming call taking
                // over) may not deliver a pointer-up at all. A stuck-open mic
                // is the worst failure mode here, so this stops it regardless
                // of whether the gesture ever saw a release.
                Lifecycle.Event.ON_STOP -> {
                    TripTrackingService.setUiVisible(context, MapSurface.PHONE, false)
                    PushToTalk.stopTalking()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            TripTrackingService.setUiVisible(context, MapSurface.PHONE, false)
            PushToTalk.stopTalking()
        }
    }
}

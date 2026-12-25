package com.jellemax.detour.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.jellemax.detour.audio.NavVoice
import com.jellemax.detour.data.NavAnnouncer
import com.jellemax.detour.data.Settings
import com.jellemax.detour.map.NavTrace
import com.jellemax.detour.net.ConvoyLiveClient

/**
 * MapScreen's spoken guidance: the one [NavVoice] engine, the [NavAnnouncer]
 * that words the turns, and [announceAloud], the gate every spoken warning and
 * turn goes through. Built by [rememberMapGuidanceVoice].
 */
internal class MapGuidanceVoice(val navVoice: NavVoice, val announcer: NavAnnouncer) {
    fun announceAloud(text: String) {
        // Read off the StateFlows rather than the composed state: the camera
        // warning's collector runs while the app is backgrounded, and the
        // composed copies do not update there.
        if (!Settings.voiceGuidance.value) return
        // A live convoy owns the output. During a push-to-talk burst the
        // device is in MODE_IN_COMMUNICATION routed to the speaker, holding
        // AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK (audio/CommsAudioRoute.kt, taken
        // per burst by audio/CommsAudioGate.kt) — so a guidance prompt would
        // not duck anything, it would talk over the riders you are talking
        // to, through a route nobody has measured. activeConvoyId is the closest observable to "the service is
        // running"; FriendsScreen.kt:681 records that the two are not exactly
        // the same thing.
        if (ConvoyLiveClient.activeConvoyId.value != null) return
        navVoice.speak(text)
    }
}

/**
 * The voice for one MapScreen composition: shut down when it leaves, and cut
 * mid-sentence when Settings mutes guidance.
 */
@Composable
internal fun rememberMapGuidanceVoice(): MapGuidanceVoice {
    val context = LocalContext.current
    // ---- spoken guidance ---------------------------------------------------
    //
    // The phone was the only navigating surface with no voice: the head unit and
    // iOS have spoken turns since they shipped, while Settings.voiceGuidance had
    // three consumers and two voices. Register decision 1, full parity.
    //
    // Declared up here rather than beside the nav loop because four call sites
    // below need it — stopNavigation, startNavigation, the camera collector and
    // the nav loop — and Kotlin resolves local declarations in order.
    val navVoice = remember { NavVoice(context, onSpoken = { NavTrace.phone.spoken(it) }) }
    DisposableEffect(Unit) {
        onDispose {
            // Not stop(): the engine connection and any held focus request
            // outlive the composition otherwise. The car does the same in its
            // onDestroy (car/NavScreen.kt:199-202).
            navVoice.shutdown()
        }
    }
    val announcer = remember { NavAnnouncer() }

    // Muting has to cut the sentence already in flight, which is what the car's
    // speaker button does (car/NavScreen.kt:479-480). A raw collect and not
    // collectAsStateWithLifecycle: a mute has to land while the app is in the
    // background, which is exactly where the lifecycle-aware copy stops
    // updating.
    LaunchedEffect(Unit) {
        Settings.voiceGuidance.collect { on -> if (!on) navVoice.stop() }
    }
    return remember { MapGuidanceVoice(navVoice, announcer) }
}

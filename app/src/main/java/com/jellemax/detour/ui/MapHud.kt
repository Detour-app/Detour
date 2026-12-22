package com.jellemax.detour.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jellemax.detour.R
import com.jellemax.detour.audio.PushToTalk
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.data.FeatureFlags
import com.jellemax.detour.data.Flag
import com.jellemax.detour.data.SpeedCameras
import com.jellemax.detour.data.isOn
import com.jellemax.detour.drive.CameraWarner
import com.jellemax.detour.presentation.SpeedHudState
import com.jellemax.detour.presentation.speedHudStateFrom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Whether [Flag.CONVOY_PTT] is on, following a flags refresh that lands while the screen is
 *  up. Gates the talk button and both microphone prompts (map and Friends), not playback. */
@Composable
internal fun convoyPttOn(): Boolean {
    val flags by FeatureFlags.readings.collectAsStateWithLifecycle()
    return flags.isOn(Flag.CONVOY_PTT)
}

/** Hold to talk; only shown while a convoy's live relay is connected (see
 *  ConvoyLiveService). Solid red while you're pressing it; a primary-colored
 *  ring while [talking] — a friend currently transmitting — so incoming PTT
 *  audio isn't silent-and-invisible. */
@Composable
internal fun PushToTalkButton(talking: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val containerColor = when {
        pressed -> MaterialTheme.colorScheme.error
        talking -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Surface(
        modifier = modifier
            .size(64.dp)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        if (ContextCompat.checkSelfPermission(
                                context, Manifest.permission.RECORD_AUDIO,
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            return@detectTapGestures
                        }
                        pressed = true
                        // Off the main thread: AudioRecord construction and
                        // stopTalking's join(500) can both take real time,
                        // and this fires from a gesture handler on a screen
                        // meant to be glanced at while riding.
                        // The press is recorded here, in gesture order, so the
                        // two jobs below may run in either order (a quick tap).
                        val token = PushToTalk.press()
                        scope.launch(Dispatchers.IO) { PushToTalk.startTalking(token) }
                        try {
                            awaitRelease()
                        } finally {
                            pressed = false
                            scope.launch(Dispatchers.IO) { PushToTalk.stopTalking(token) }
                        }
                    },
                )
            },
        shape = CircleShape,
        color = containerColor,
        shadowElevation = 4.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Filled.Mic,
                contentDescription = "Push to talk",
                tint = if (pressed) MaterialTheme.colorScheme.onError
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** The island's width: room for a three-digit speed at 36 sp bold (about
 *  61 dp) and for [ISLAND_SIGN_SIZE] with a margin either side of it. */
internal val ISLAND_WIDTH = 72.dp

/** The posted-limit sign inside the island: smaller than the island so the
 *  speed digits (36 sp) outrank the sign's number (0.38 x 56 = 21 dp) in the
 *  glance, which is the island's job. Centred under the readout. */
private val ISLAND_SIGN_SIZE = 56.dp

/** Speed, the posted limit for the road we're on and — inside a
 *  trajectcontrole — the running average, stacked in one island at the top-left
 *  of the map. The whole island fills solid `error` red once we're over the limit by
 *  `SpeedLimitTracker.isOverLimit` — the same rule the head unit's dial and the
 *  trip recorder's over-limit time apply, so nothing on screen can contradict
 *  this island.
 *
 *  Renders [state] and computes nothing: the numbers and their wording come
 *  from `:shared`. Drawn whether or not the vehicle is moving — a map parked at
 *  a light keeps its instruments, the way the head unit always has. */
@Composable
internal fun SpeedHud(state: SpeedHudState, modifier: Modifier = Modifier) {
    val onIsland = if (state.speeding) MaterialTheme.colorScheme.onError
        else MaterialTheme.colorScheme.onSurface
    val onIslandMuted = if (state.speeding) MaterialTheme.colorScheme.onError
        else MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        modifier = modifier.width(ISLAND_WIDTH).glassBorder(CircleShape)
            .semantics(mergeDescendants = true) { if (state.speeding) stateDescription = "Over the speed limit" },
        shape = CircleShape,
        colors = if (state.speeding) CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.error,
        ) else glassCardColors(),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
    ) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                state.speedText,
                style = DetourType.hud,
                // A wrapped or clipped "120" would read as 12 km/h while
                // speeding: one line, shrunk to fit at a large font scale.
                maxLines = 1,
                softWrap = false,
                autoSize = DetourType.hudAutoSize,
                fontWeight = FontWeight.Bold,
                color = onIsland,
                modifier = Modifier.padding(top = 10.dp),
            )
            Text(
                "km/h",
                style = MaterialTheme.typography.labelSmall,
                color = onIslandMuted,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            // Inside a trajectcontrole: the running average is the number the
            // camera pair actually measures — the one that writes the fine —
            // so it gets a rule above it and reads as its own instrument
            // rather than a second line of the dial.
            //
            // Its over-limit state is signalled independently of the dial's:
            // "over right now *and* over on average" is the ordinary case in a
            // section, and is exactly when the average is the number that
            // matters. Error red on the red island would be unreadable, so the
            // rule carries the signal instead of the digits — it thickens and
            // takes the accent, `error` on the glass island and
            // `onError` on the red one, and the label drops its
            // muting with it.
            state.averageText?.let { average ->
                val overAccent = when {
                    !state.averageOverLimit -> null
                    state.speeding -> MaterialTheme.colorScheme.onError
                    else -> MaterialTheme.colorScheme.error
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = if (overAccent == null) 1.dp else 2.dp,
                    color = overAccent ?: (if (state.speeding) onIslandMuted
                        else MaterialTheme.colorScheme.outlineVariant).copy(alpha = 0.4f),
                )
                Text(
                    average,
                    style = DetourType.stat,
                    fontWeight = FontWeight.Bold,
                    color = overAccent ?: onIsland,
                    modifier = Modifier.padding(top = 4.dp),
                )
                // "avg", not "avg km/h": the island prints its unit once,
                // under the dial, and both numbers in it are km/h.
                Text(
                    "avg",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (overAccent == null) onIslandMuted else onIsland,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            // At the foot of the island, and absent entirely when
            // there is no posted limit — SpeedLimitSign draws nothing on null.
            Crossfade(
                targetState = state.limitSignText,
                animationSpec = tween(300),
                label = "speedLimit",
            ) {
                SpeedLimitSign(it, size = ISLAND_SIGN_SIZE, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
    }
}

/** The speed island as the map draws it: [SpeedHud] over the OBD2 signal-lost
 *  label and the lean gauge ([LeanGaugeSlot], which draws nothing unless a
 *  LeanLogger is feeding a lean-tracking trip). [state]'s over-limit threshold is left at its default on purpose: it
 *  is SpeedLimitTracker.OVER_LIMIT_TOLERANCE_KMH, the one the car dial and the
 *  trip recorder compare against too, so naming it at the call site would only
 *  be a second place for it to drift. [obd2Lost] is an adapter that fed this
 *  trip and has since dropped — `obd2FedThisTrip`, because Obd2Connection never
 *  resets lastDataAtMs. */
@Composable
internal fun SpeedIsland(state: SpeedHudState, obd2Lost: Boolean, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SpeedHud(state)
        Obd2SignalLostLabel(lost = obd2Lost)
        // Reads the gauge flow itself, so its ticks recompose only the slot (#900).
        LeanGaugeSlot()
    }
}

/** [SpeedIsland]'s state, as a [State] the caller reads where it draws the
 *  island. [RetainedMap.displaySpeedKmh] eases every frame while the speed
 *  changes; read straight in MapScreen's Scaffold content lambda it put the
 *  whole map content in the invalidation set each frame (#900). Behind
 *  derivedStateOf the reader recomposes only when a formatted field changes:
 *  the shown whole km/h, the speeding flag, the sign or the Ø. [limitKmh] is
 *  a lambda so a delegated read (navState) stays live inside the derivation. */
@Composable
internal fun rememberSpeedHudState(retained: RetainedMap, limitKmh: () -> Double?): State<SpeedHudState> =
    remember(retained) {
        derivedStateOf {
            speedHudStateFrom(
                speedKmh = retained.displaySpeedKmh,
                limitKmh = limitKmh(),
                averageKmh = retained.sectionState.reading.averageKmh,
                averageLimitKmh = retained.sectionState.reading.limitKmh,
            )
        }
    }

/** "OBD2 signal lost" — shown under the speed HUD when an adapter that was
 *  feeding this trip has dropped and not yet reconnected (gated by the caller).
 *  A no-op when [lost] is false so the caller can place it unconditionally. */
@Composable
internal fun Obd2SignalLostLabel(lost: Boolean) {
    if (!lost) return
    Text(
        "OBD2 signal lost",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.error,
    )
}


/** What the camera banner leaves free at the end while not navigating: the top
 *  chrome's 40 dp rail buttons plus an 8 dp gap. Both sit inside the same 12 dp
 *  screen padding, so this is all the banner has to add to stay off the rail. */
private val CAMERA_BANNER_RAIL_CLEARANCE = 48.dp

/** The camera a warning was given for, and the distance left to it, under the
 *  navigation banner while it is still ahead (#549). [countdown] is
 *  `CameraWarner.Step.countdown`, so the banner appears with the chime and goes
 *  once the camera is passed or out of reach; the decision is all CameraWarner's.
 *  Worded from the camera kind rather than from `Countdown.text`, which is the
 *  English sentence the voice speaks.
 *
 *  [navigating]: under the navigation banner it takes the gap the speed island
 *  takes; idle, the top chrome's rail is beside it instead, so it keeps clear. */
@Composable
internal fun CameraBanner(countdown: CameraWarner.Countdown, navigating: Boolean) {
    val label = when (countdown.kind) {
        SpeedCameras.CameraKind.SPEED -> R.string.map_camera_banner_speed
        SpeedCameras.CameraKind.RED_LIGHT -> R.string.map_camera_banner_red_light
        SpeedCameras.CameraKind.COMBINED -> R.string.map_camera_banner_combined
    }
    val icon = if (countdown.kind == SpeedCameras.CameraKind.SPEED) R.drawable.ic_map_camera
        else R.drawable.ic_map_camera_redlight
    Card(
        modifier = Modifier
            .padding(
                top = if (navigating) 10.dp else 0.dp,
                end = if (navigating) 0.dp else CAMERA_BANNER_RAIL_CLEARANCE,
            )
            .glassBorder(MaterialTheme.shapes.extraLarge),
        shape = MaterialTheme.shapes.extraLarge,
        colors = glassCardColors(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The map marker's own drawable, untinted, so the banner and the
            // marker it points at read as the same thing.
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = Color.Unspecified,
                modifier = Modifier.size(28.dp),
            )
            Text(
                formatDistanceKm(countdown.distanceMeters),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                stringResource(label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}

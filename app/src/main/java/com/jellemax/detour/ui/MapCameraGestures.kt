package com.jellemax.detour.ui

import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.jellemax.detour.drive.GroupSpin
import com.jellemax.detour.map.CameraAuthority
import com.jellemax.detour.map.FollowCamera
import com.jellemax.detour.tracking.TripTrackingService
import kotlin.math.abs

/**
 * The camera's inputs from MapScreen: a drag or pinch parks it, rotation is locked
 * while navigating, and driving off takes it back. Each effect keeps the key list it
 * had in MapScreen; [spinOffer] is only ever read as `== null` / `!= null`, so the
 * drive-off collector does not restart on every convoy vote.
 */
@Composable
internal fun MapCameraGestures(s: MapScreenState, retained: RetainedMap, spinOffer: GroupSpin?) {
    val mapView = retained.mapView
    val mapLibreMap = retained.map
    val context = LocalContext.current

    // Park the camera as soon as the map is dragged or pinched. A camera-move
    // listener can't be used for this: the frame loop moves the camera every
    // frame, so it would fire constantly and couldn't tell us from the user.
    // The touch listener returns false, leaving MapView to handle the gesture.
    DisposableEffect(mapView) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        mapView.setOnTouchListener { _, event ->
            fun park() {
                s.camAuthority = CameraAuthority.reduce(
                    s.camAuthority,
                    CameraAuthority.Action.Gesture(System.currentTimeMillis()),
                )
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                // Second finger down is a pinch starting; no slop test needed.
                MotionEvent.ACTION_POINTER_DOWN -> park()
                MotionEvent.ACTION_MOVE ->
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) park()
                // A tap that never left the slop circle keeps following: it was
                // a long-press pin drop or a marker tap, not a pan. That guard
                // is GestureEnd's - it leaves an unparked camera alone.
                MotionEvent.ACTION_UP -> {
                    s.camAuthority = CameraAuthority.reduce(
                        s.camAuthority,
                        CameraAuthority.Action.GestureEnd(System.currentTimeMillis()),
                    )
                }
            }
            false
        }
        onDispose { mapView.setOnTouchListener(null) }
    }

    // Nothing rotates the map out from under a heading-up camera while navigating.
    // The map has no compass (RetainedMap turns it off), and a two-finger brush
    // parks the camera before it turns anything, so a stray rotation used to sit
    // there — skewed, unlabelled and with no way back — until the rider drove off
    // fast enough for FollowCamera to resume. Pinch and pan are untouched; only the
    // rotation goes, which is what the head unit has always done
    // (car/CarMapRenderer.kt). Off route it stays off too: the camera is still
    // heading-up, and a reroute is not the moment to hand rotation back.
    LaunchedEffect(mapLibreMap, s.navigating) {
        mapLibreMap?.uiSettings?.isRotateGesturesEnabled = !s.navigating
    }

    // Driving off takes the camera back; the rule is FollowCamera's. The keys are
    // derived booleans on purpose - keying on the collections themselves would
    // restart this collector on every convoy vote.
    LaunchedEffect(s.camAuthority.camSuspended, s.spinning, s.candidates.isEmpty(), spinOffer == null) {
        if (!FollowCamera.shouldWatch(
                camSuspended = s.camAuthority.camSuspended,
                spinning = s.spinning,
                hasCandidates = s.candidates.isNotEmpty(),
                hasSpinOffer = spinOffer != null,
            )
        ) {
            return@LaunchedEffect
        }
        TripTrackingService.lastFix.collect { fix ->
            fix ?: return@collect
            if (FollowCamera.shouldResume(
                    speedMps = fix.speedMps,
                    nowMs = System.currentTimeMillis(),
                    lastGestureMs = s.camAuthority.lastGestureMs,
                )
            ) {
                s.camAuthority = CameraAuthority.reduce(
                    s.camAuthority,
                    CameraAuthority.Action.DriveOffResumed,
                )
            }
        }
    }
}

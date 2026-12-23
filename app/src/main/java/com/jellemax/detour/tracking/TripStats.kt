package com.jellemax.detour.tracking

import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.drive.SpeedLimitTracker

data class TripStats(
    val startTimeMs: Long,
    /** Fixed when the trip began. Switching mode tabs mid-ride must not change
     *  which stats the running trip is recording, or claim to have recorded. */
    val mode: TravelMode = TravelMode.CAR,
    val durationMs: Long = 0,
    val distanceMeters: Double = 0.0,
    val currentSpeedMps: Double = 0.0,
    val topSpeedMps: Double = 0.0,
    val currentLeanAngleDeg: Double = 0.0,
    val maxLeanAngleDeg: Double = 0.0,
    val currentGForce: Double = 0.0,
    val maxGForce: Double = 0.0,
    val hardBrakeCount: Int = 0,
    val hardAccelCount: Int = 0,
    val hardCornerCount: Int = 0,
    val stopCount: Int = 0,
    /** True while the current fix reads over the posted limit, by
     *  [SpeedLimitTracker.isOverLimit] — the same rule the speed dial reddens
     *  on, so the card cannot contradict the sign next to it. A live HUD
     *  signal, not a count; carries the previous value forward on a fix with no
     *  real speed measurement rather than flickering off. */
    val currentlyOverLimit: Boolean = false,
)

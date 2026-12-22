package com.jellemax.detour.presentation

import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.roundToInt

/** What the lean gauge draws. Degrees are whole; the max fields are unsigned, [leanDeg] is signed (right positive). */
data class LeanGaugeState(
    val leanDeg: Int,
    val maxLeftDeg: Int,
    val maxRightDeg: Int,
    val lost: Boolean,
)

/**
 * Per-trip peaks and freshness behind the gauge. One instance per recorder:
 * [onSample] runs on the BLE thread, [state] and [freshLeanDeg] on another, so
 * everything lives in one immutable snapshot swapped through a volatile field.
 *
 * Contract: [onSample] and [reset] must not run concurrently (the caller
 * serialises them, e.g. under one lock); [state] and [freshLeanDeg] are safe
 * from any thread.
 */
class LeanGaugeTracker {
    private class Snapshot(val leanDeg: Double, val maxLeft: Double, val maxRight: Double, val lastSampleMs: Long)

    @Volatile
    private var snap: Snapshot? = null

    /** Not concurrent with [reset]. A non-finite [leanDeg] (bad sensor data) is ignored. */
    fun onSample(leanDeg: Double, speedMps: Double, nowMs: Long) {
        if (!leanDeg.isFinite()) return
        val prev = snap
        val riding = speedMps >= MIN_PEAK_SPEED_MPS
        snap = Snapshot(
            leanDeg = leanDeg,
            maxLeft = max(prev?.maxLeft ?: 0.0, if (riding) -leanDeg else 0.0),
            maxRight = max(prev?.maxRight ?: 0.0, if (riding) leanDeg else 0.0),
            lastSampleMs = nowMs,
        )
    }

    fun state(nowMs: Long): LeanGaugeState? {
        val s = snap ?: return null
        return LeanGaugeState(
            leanDeg = s.leanDeg.roundToInt(),
            maxLeftDeg = s.maxLeft.roundToInt(),
            maxRightDeg = s.maxRight.roundToInt(),
            lost = nowMs - s.lastSampleMs >= FRESH_MS,
        )
    }

    /** The unrounded lean, or null when there is no sample or it is stale. */
    fun freshLeanDeg(nowMs: Long): Double? =
        snap?.takeIf { nowMs - it.lastSampleMs < FRESH_MS }?.leanDeg

    /** Not concurrent with [onSample]. */
    fun reset() {
        snap = null
    }

    companion object {
        const val FRESH_MS = 500L
        /** ~11 km/h. Below it, "lean" is steering-head geometry, not the bike leaning:
         *  turning the bars while stopped or walking the bike tips a bar-mounted phone
         *  via the fork's rake alone. Gates the gauge's peaks and the trip's recorded lean. */
        const val MIN_PEAK_SPEED_MPS = 3.0
        const val DIAL_MAX_DEG = 60
    }
}

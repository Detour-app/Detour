package com.jellemax.detour.drive

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private const val DEG_PER_RAD = 180.0 / PI
private const val RAD_PER_DEG = PI / 180.0
private const val G_MPS2 = 9.80665

/** Gaps longer than this are not integrated over; the sample snaps to the accelerometer. */
private const val MAX_DT_SEC = 1.0

/**
 * One sample's worth of input. The axes are the sensor's own: X along the
 * direction of travel, Z out of the bike's plane. Three fields are angular
 * rates in the same units, so the named fields keep a swap from compiling.
 */
data class LeanInput(
    /** Lateral specific force, g. */
    val ay: Double,
    /** Normal specific force, g (+1 upright at rest). */
    val az: Double,
    /** About X, the travel axis. */
    val rollRateDps: Double,
    /** About Y, the lateral axis. */
    val pitchRateDps: Double,
    /** About Z, the bike's normal. */
    val yawRateDps: Double,
    /** Road speed; 0 means unknown, which disables the turn correction. */
    val speedMps: Double,
    /** Since the previous call. */
    val dtSec: Double,
)

/**
 * Roll from the accelerometer alone: atan2(ay, az). Correct at rest or in a
 * straight line at constant velocity, systematically wrong in a turn (see
 * [LeanFilter]).
 */
internal fun accelRollDeg(ay: Double, az: Double): Double = atan2(ay, az) * DEG_PER_RAD

/**
 * The turn's lateral acceleration in g, signed like roll: positive leaning
 * towards +Y.
 *
 * This is speed times the earth-vertical turn rate, which is not the gyro's Z
 * on its own once the bike leans: Z has tipped out of vertical by the lean, so
 * the vertical component is recovered from the Y and Z rates using the current
 * lean estimate. At 45 degrees raw Z would understate the turn rate by 30%.
 */
internal fun centripetalG(input: LeanInput, leanDegEstimate: Double): Double {
    val lean = leanDegEstimate * RAD_PER_DEG
    // The vertical axis in body coordinates is (0, sin, cos).
    val yawRateDps = input.pitchRateDps * sin(lean) + input.yawRateDps * cos(lean)
    return input.speedMps * (yawRateDps * RAD_PER_DEG) / G_MPS2
}

/**
 * Roll from the accelerometer with the centripetal part of the measured vector
 * removed, using the current lean estimate to resolve the correction into body
 * axes. Reads true lean in a steady turn, which [accelRollDeg] cannot.
 */
internal fun turnCompensatedRollDeg(input: LeanInput, leanDegEstimate: Double): Double {
    val latG = centripetalG(input, leanDegEstimate)
    val lean = leanDegEstimate * RAD_PER_DEG
    // Measured = gravity + horizontal centripetal term, both resolved into body
    // axes by the lean. Subtracting the centripetal components leaves gravity.
    val ay = input.ay - latG * cos(lean)
    val az = input.az + latG * sin(lean)
    return accelRollDeg(ay, az)
}

/**
 * Complementary filter fusing accelerometer roll with gyro rate, for a lean
 * angle that stays right through a corner.
 *
 * Parity copy of moto_hud/src/lean_angle.cpp; its tests are
 * tools/test_lean_angle.cpp, mirrored in LeanFilterTest. Change both or neither.
 *
 * The accelerometer alone cannot do this, and not merely because it is noisy:
 * in a steady coordinated turn the bike leans until gravity and the turn's
 * centripetal acceleration resolve to a vector straight down the bike's own
 * normal axis. atan2(ay, az) of that reads zero lean at any lean angle. It is
 * a systematic error, not noise, so no amount of filtering removes it: a plain
 * complementary filter sags towards upright for as long as the corner lasts,
 * then overshoots the other way on the exit.
 *
 * So the accel term is corrected before it is fused: given road speed and the
 * earth-vertical component of the gyro's yaw rate, the centripetal part of the
 * measured vector is subtracted out, leaving the gravity part that carries
 * lean. That correction needs a lean angle to resolve into body axes, which is
 * the very thing being estimated, so the filter's current estimate is used; it
 * converges because it starts close.
 *
 * The gyro's integral still carries the fast roll transients, where the accel
 * correction lags; the corrected accel term keeps the integral from drifting,
 * mid-corner as well as at rest.
 *
 * With speedMps left at 0 (no fix, or standing still) no correction is applied
 * and this degrades to the plain gravity-only filter, which is right at rest
 * and wrong mid-corner, but at a standstill there is no corner to be wrong in.
 *
 * [tauSec] is the time constant of the accel correction, turned per call into
 * the complementary weight tau/(tau+dt). Seconds rather than a fixed alpha
 * because alpha alone is meaningless without a call rate, and the sample rate
 * jitters.
 */
class LeanFilter(private val tauSec: Double = 2.0) {
    var angleDeg: Double = 0.0
        private set
    private var initialized = false

    /**
     * Advances the filter by one sample and returns the new lean angle.
     *
     * The first call, or a non-positive or implausibly large dtSec (a stall or
     * pause), snaps straight to the gravity-only accel reading instead of
     * integrating over a gap that was never sampled.
     */
    fun update(input: LeanInput): Double {
        if (!initialized || input.dtSec <= 0.0 || input.dtSec > MAX_DT_SEC) {
            angleDeg = accelRollDeg(input.ay, input.az)
            initialized = true
            return angleDeg
        }
        val accelDeg = turnCompensatedRollDeg(input, angleDeg)
        val gyroDeg = angleDeg + input.rollRateDps * input.dtSec
        val alpha = tauSec / (tauSec + input.dtSec)
        angleDeg = alpha * gyroDeg + (1.0 - alpha) * accelDeg
        return angleDeg
    }
}

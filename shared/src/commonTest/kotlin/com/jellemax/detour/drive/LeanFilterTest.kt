package com.jellemax.detour.drive

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals

/** Mirror of moto_hud/tools/test_lean_angle.cpp. Change both or neither. */
class LeanFilterTest {
    private fun assertNear(got: Double, want: Double, tol: Double, what: String) =
        assertEquals(want, got, tol, what)

    /**
     * What the sensors read on a bike held at [leanDeg] in a steady coordinated turn.
     * The turn's lateral acceleration balances the lean, a_c = -g*tan(lean), so the
     * resultant lies along the bike's normal axis: ay reads zero at any lean and az
     * reads 1/cos(lean). The earth-vertical turn rate follows from a_c = v*yawRate
     * and projects onto the tilted Y and Z as sin(lean) and cos(lean).
     */
    private fun coordinatedTurn(
        leanDeg: Double,
        speedMps: Double,
        rollRateDps: Double,
        dtSec: Double,
    ): LeanInput {
        val lean = leanDeg * PI / 180.0
        val latG = -tan(lean)
        var pitch = 0.0
        var yaw = 0.0
        if (speedMps > 0.0) {
            val yawRateDps = (latG * 9.80665 / speedMps) * (180.0 / PI)
            pitch = yawRateDps * sin(lean)
            yaw = yawRateDps * cos(lean)
        }
        return LeanInput(
            ay = latG * cos(lean) + sin(lean),
            az = -latG * sin(lean) + cos(lean),
            rollRateDps = rollRateDps,
            pitchRateDps = pitch,
            yawRateDps = yaw,
            speedMps = speedMps,
            dtSec = dtSec,
        )
    }

    /** Tilted but not turning: gravity lands on ay in full, nothing balances it. */
    private fun atRest(leanDeg: Double, rollRateDps: Double, dtSec: Double): LeanInput {
        val lean = leanDeg * PI / 180.0
        return LeanInput(
            ay = sin(lean), az = cos(lean), rollRateDps = rollRateDps,
            pitchRateDps = 0.0, yawRateDps = 0.0, speedMps = 0.0, dtSec = dtSec,
        )
    }

    private fun filterAt(deg: Double): LeanFilter =
        LeanFilter().also { it.update(atRest(deg, 0.0, 0.1)) }

    @Test
    fun accelRollUpright() {
        assertNear(accelRollDeg(0.0, 1.0), 0.0, 0.01, "upright reads zero lean")
    }

    @Test
    fun accelRollKnownAngles() {
        val rad = 30.0 * PI / 180.0
        assertNear(accelRollDeg(sin(rad), cos(rad)), 30.0, 0.5, "30 degrees reads back")
        assertNear(accelRollDeg(-sin(rad), cos(rad)), -30.0, 0.5, "other way is negative")
    }

    @Test
    fun accelAloneIsBlindInATurn() {
        val input = coordinatedTurn(30.0, 25.0, 0.0, 0.1)
        assertNear(accelRollDeg(input.ay, input.az), 0.0, 0.5, "raw accel reads upright mid-corner")
        assertNear(input.az, 1.155, 0.01, "and 1.15g on the normal axis")
    }

    @Test
    fun centripetalGRecoversLateralAccel() {
        for (speed in listOf(10.0, 25.0, 45.0)) {
            val input = coordinatedTurn(30.0, speed, 0.0, 0.1)
            assertNear(centripetalG(input, 30.0), -0.577, 0.01, "centripetal term at $speed m/s")
        }
    }

    @Test
    fun compensatedAccelReadsTrueLean() {
        for (lean in listOf(-45.0, -20.0, 0.0, 20.0, 45.0)) {
            val input = coordinatedTurn(lean, 25.0, 0.0, 0.1)
            assertNear(turnCompensatedRollDeg(input, lean), lean, 0.5, "true lean at $lean")
        }
    }

    @Test
    fun compensationConvergesFromABadEstimate() {
        val input = coordinatedTurn(30.0, 25.0, 0.0, 0.1)
        var estimate = 0.0
        repeat(20) { estimate = turnCompensatedRollDeg(input, estimate) }
        assertNear(estimate, 30.0, 0.5, "fixed point is the true lean")
    }

    @Test
    fun firstSampleSnapsToAccel() {
        val f = LeanFilter()
        assertNear(f.update(atRest(30.0, 999.0, 0.1)), 30.0, 0.5, "first call ignores gyro")
    }

    @Test
    fun heldLeanStaysPut() {
        val f = filterAt(30.0)
        repeat(200) { f.update(coordinatedTurn(30.0, 25.0, 0.0, 0.1)) }
        assertNear(f.angleDeg, 30.0, 1.0, "a held lean does not sag towards upright")
    }

    @Test
    fun wholeCornerTracks() {
        val f = LeanFilter()
        f.update(atRest(0.0, 0.0, 0.0))
        val dt = 0.1
        var trueDeg = 0.0
        var worstErr = 0.0
        for (i in 0 until 160) {
            val t = i * dt
            val rate = when {
                t < 1.0 -> 30.0
                t >= 9.0 && t < 10.0 -> -30.0
                else -> 0.0
            }
            trueDeg += rate * dt
            f.update(coordinatedTurn(trueDeg, 25.0, rate, dt))
            worstErr = maxOf(worstErr, abs(f.angleDeg - trueDeg))
        }
        assertNear(worstErr, 0.0, 4.0, "tracks a whole corner within a few degrees")
        assertNear(f.angleDeg, 0.0, 1.0, "back at zero after the exit")
    }

    @Test
    fun timeConstantIsIndependentOfCallRate() {
        val settled = listOf(0.1, 0.01).map { rate ->
            val f = filterAt(30.0)
            repeat((5.0 / rate).toInt()) { f.update(atRest(0.0, 0.0, rate)) }
            f.angleDeg
        }
        assertNear(settled[0], settled[1], 0.5, "decay over 5s same at 10 Hz and 100 Hz")
        assertNear(settled[0], 30.0 * exp(-2.5), 1.0, "matches the nominal 2s tau")
    }

    @Test
    fun accelPullsBackDriftOverTime() {
        val f = filterAt(30.0)
        repeat(200) { f.update(atRest(0.0, 0.0, 0.1)) }
        assertNear(f.angleDeg, 0.0, 1.0, "accel erases stale drift")
    }

    @Test
    fun largeGapSnapsInsteadOfIntegrating() {
        val f = filterAt(5.0)
        assertNear(f.update(atRest(30.0, 500.0, 2.0)), 30.0, 0.5, "implausible dt snaps to accel")
    }

    @Test
    fun noSpeedDegradesToGravityOnly() {
        val f = filterAt(0.0)
        repeat(200) { f.update(atRest(20.0, 0.0, 0.1)) }
        assertNear(f.angleDeg, 20.0, 1.0, "with no speed the filter tracks static tilt")
    }
}

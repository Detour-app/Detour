package com.jellemax.detour.drive

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val RAD_30 = kotlin.math.PI / 6

class LeanLoggerLeanTest {
    private val bias = LeanLoggerCalibration(gyroBiasCounts = listOf(2973.01, 745.35, -62.10))

    private fun sample(t: Long, ax: Int, az: Int, gy: Int = 0, gx: Int = 0, gz: Int = 0) =
        LeanLoggerSample(0, t, ax, 0, az, gx, gy, gz, 0)

    private fun lean(mount: LeanLoggerMount, cal: LeanLoggerCalibration = LeanLoggerCalibration(), offset: Double = 0.0) =
        LeanLoggerLean(cal, mount, offset)

    private val ax30 = -(sin(RAD_30) * 8192).roundToInt()
    private val az30 = (cos(RAD_30) * 8192).roundToInt()

    @Test
    fun usbRearRightLeanIsPositive() {
        val got = lean(LeanLoggerMount.USB_REAR, bias).update(sample(0, ax30, az30, 745, 2973, -62), 0.0)
        assertEquals(30.0, got, 0.5)
    }

    @Test
    fun usbForwardFlipsSign() {
        val got = lean(LeanLoggerMount.USB_FORWARD, bias).update(sample(0, ax30, az30, 745, 2973, -62), 0.0)
        assertEquals(-30.0, got, 0.5)
    }

    @Test
    fun benchTiltReadsLeft() {
        val s = sample(0, (-0.74 * 8192).roundToInt(), (0.61 * 8192).roundToInt())
        assertTrue(lean(LeanLoggerMount.USB_FORWARD).update(s, 0.0) < 0)
    }

    @Test
    fun biasIsSubtracted() {
        val l = lean(LeanLoggerMount.USB_REAR, LeanLoggerCalibration(gyroBiasCounts = listOf(0.0, 745.0, 0.0)))
        var last = 0.0
        repeat(500) { last = l.update(sample(it * 10_000L, 0, 8192, gy = 745), 0.0) }
        assertTrue(abs(last) < 0.5, "lean $last")
    }

    @Test
    fun missingBiasUsesZero() {
        assertEquals(LeanLoggerCalibration(), LeanLoggerCalibration.fromInfoJson("{}"))
        val info = """{"gyro_lsb_per_dps":65.5,"accel_lsb_per_g":8192,"bias_valid":true,""" +
            """"gyro_bias_counts":[2973.01,745.35,-62.10]}"""
        assertEquals(listOf(2973.01, 745.35, -62.10), LeanLoggerCalibration.fromInfoJson(info).gyroBiasCounts)
        assertEquals(LeanLoggerCalibration(), LeanLoggerCalibration.fromInfoJson("not json"))
        val invalid = """{"bias_valid":false,"gyro_bias_counts":[1,2,3]}"""
        assertEquals(listOf(0.0, 0.0, 0.0), LeanLoggerCalibration.fromInfoJson(invalid).gyroBiasCounts)
    }

    @Test
    fun biasValidFalseFromInfo() {
        val cal = LeanLoggerCalibration.fromInfoJson("""{"bias_valid":false,"gyro_bias_counts":[1,2,3]}""")
        assertFalse(cal.biasValid)
    }

    @Test
    fun missingInfoIsNotBiasValid() {
        assertFalse(LeanLoggerCalibration().biasValid)
        assertFalse(LeanLoggerCalibration.fromInfoJson("{}").biasValid)
        assertFalse(LeanLoggerCalibration.fromInfoJson("not json").biasValid)
        // No bias_valid key but a bias array: an older firmware that always had one.
        assertTrue(LeanLoggerCalibration.fromInfoJson("""{"gyro_bias_counts":[1,2,3]}""").biasValid)
    }

    @Test
    fun realInfoLineIsBiasValid() {
        // As the firmware's publishInfo() writes it.
        val info = """{"fw":"0.3.0","rate_hz":100,"dlpf_cfg":3,"gyro_fs_dps":500,"accel_fs_g":4,""" +
            """"gyro_lsb_per_dps":65.5,"accel_lsb_per_g":8192,"temp_lsb_per_c":340,"temp_offset_c":36.53,""" +
            """"bias_valid":true,"gyro_bias_counts":[2973.01,745.35,-62.10],""" +
            """"packet":"<H seq + n*<I7h (t_us,ax,ay,az,gx,gy,gz,temp)","status":"<BBHIII"}"""
        val cal = LeanLoggerCalibration.fromInfoJson(info)
        assertTrue(cal.biasValid)
        assertEquals(listOf(2973.01, 745.35, -62.10), cal.gyroBiasCounts)
    }

    @Test
    fun nonPositiveScaleFallsBack() {
        val cal = LeanLoggerCalibration.fromInfoJson("""{"gyro_lsb_per_dps":0,"accel_lsb_per_g":-8192}""")
        assertEquals(LeanLoggerCalibration().gyroLsbPerDps, cal.gyroLsbPerDps)
        assertEquals(LeanLoggerCalibration().accelLsbPerG, cal.accelLsbPerG)
    }

    @Test
    fun uprightOffsetSubtracted() {
        val got = lean(LeanLoggerMount.USB_REAR, offset = 2.0).update(sample(0, 0, 8192), 0.0)
        assertEquals(-2.0, got, 0.1)
    }

    @Test
    fun zeroSpeedIsFinite() {
        val l = lean(LeanLoggerMount.USB_REAR)
        l.update(sample(0, ax30, az30), 0.0)
        assertTrue(l.update(sample(10_000, ax30, az30), 0.0).isFinite())
    }

    @Test
    fun clockJumpBackSnaps() {
        val l = lean(LeanLoggerMount.USB_REAR)
        l.update(sample(1_000_000, 0, 8192), 0.0)
        l.update(sample(1_010_000, 0, 8192), 0.0)
        val got = l.update(sample(5_000, ax30, az30, gy = 30_000), 0.0)
        assertEquals(accelRollDeg(-ax30 / 8192.0, az30 / 8192.0), got, 0.5)
    }

    @Test
    fun samplesMatchRows() {
        val out = mutableListOf<Byte>()
        fun le(v: Long, n: Int) = repeat(n) { out += (v shr (8 * it)).toByte() }
        le(9, 2)
        for (t in longArrayOf(100, 200)) {
            le(t, 4)
            for (v in longArrayOf(1, -2, 3, -4, 5, -6, 7)) le(v, 2)
        }
        val packet = out.toByteArray()
        val s = LeanLoggerStream().samples(packet)
        val rows = LeanLoggerStream().rows(packet, 0)
        assertEquals(2, s.size)
        s.zip(rows).forEach { (x, row) ->
            assertEquals(
                "${x.seq},${x.tUs},${x.ax},${x.ay},${x.az},${x.gx},${x.gy},${x.gz},${x.temp}",
                row.substringBeforeLast(","),
            )
        }
    }

    private fun upright(mount: LeanLoggerMount, gy: Int): Double {
        val l = lean(mount, bias)
        var last = l.update(sample(0, 0, 8192, gy = 745, gx = 2973, gz = -62), 0.0)
        for (k in 1..10) last = l.update(sample(k * 10_000L, 0, 8192, gy = gy, gx = 2973, gz = -62), 0.0)
        return last
    }

    @Test
    fun gyroRollSignUsbRear() {
        assertTrue(upright(LeanLoggerMount.USB_REAR, 745 + 3000) > 2.0)
    }

    @Test
    fun gyroRollSignUsbForward() {
        assertTrue(upright(LeanLoggerMount.USB_FORWARD, 745 + 3000) < -2.0)
    }

    @Test
    fun pitchSignEntersCorrection() {
        // Held 30 degrees right at 10 m/s: a pitch rate changes the centripetal
        // correction, and USB_REAR's pitch is -gx, so +gx pulls the lean up.
        fun held(gx: Int): Double {
            val l = lean(LeanLoggerMount.USB_REAR, bias)
            var last = 0.0
            for (k in 0 until 300) last = l.update(sample(k * 10_000L, ax30, az30, gy = 745, gx = gx, gz = -62), 10.0)
            return last
        }
        assertTrue(held(2973 + 3000) > held(2973) + 1.0)
    }
}

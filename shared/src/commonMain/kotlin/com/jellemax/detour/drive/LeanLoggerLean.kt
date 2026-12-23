package com.jellemax.detour.drive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

private const val US_PER_SEC = 1e6
private const val AXES = 3

/** How the board is fixed to the bike: which way its USB connector points. */
enum class LeanLoggerMount { USB_REAR, USB_FORWARD }

/**
 * The board's scale factors and gyro zero offset, as its `info` line reports
 * them. Defaults are the MPU-6050 at +-500 dps / +-4 g with no bias.
 */
data class LeanLoggerCalibration(
    val gyroLsbPerDps: Double = 65.5,
    val accelLsbPerG: Double = 8192.0,
    /** Gyro zero offset in raw counts, order gx, gy, gz. */
    val gyroBiasCounts: List<Double> = listOf(0.0, 0.0, 0.0),
    /** The sensor has measured [gyroBiasCounts] (its first still window); until
     *  then lean would carry the whole raw gyro offset. False with no info yet. */
    val biasValid: Boolean = false,
) {
    companion object {
        /** Any missing, malformed or non-positive key keeps its default. Bias is valid
         *  with a bias array and bias_valid not false (absent: older firmware). */
        fun fromInfoJson(json: String): LeanLoggerCalibration {
            val defaults = LeanLoggerCalibration()
            val obj = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return defaults
            fun scale(key: String) = (obj[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }
            val bias = (obj["gyro_bias_counts"] as? JsonArray)?.let(::biasOrNull)
            val valid = bias != null && (obj["bias_valid"] as? JsonPrimitive)?.booleanOrNull != false
            return LeanLoggerCalibration(
                gyroLsbPerDps = scale("gyro_lsb_per_dps") ?: defaults.gyroLsbPerDps,
                accelLsbPerG = scale("accel_lsb_per_g") ?: defaults.accelLsbPerG,
                gyroBiasCounts = if (valid) bias else defaults.gyroBiasCounts,
                biasValid = valid,
            )
        }

        private fun biasOrNull(a: List<JsonElement>): List<Double>? =
            a.map { (it as? JsonPrimitive)?.doubleOrNull }.takeIf { it.size == AXES && null !in it }?.filterNotNull()
    }
}

/**
 * Raw LeanLogger samples in, bike lean out: bias, scales and the mount's axis
 * map are applied here so [LeanFilter] only ever sees the bike frame.
 *
 * Returns degrees, positive leaning right, with [uprightOffsetDeg] (the
 * reading with the bike upright on its wheels) already subtracted.
 */
class LeanLoggerLean(
    private val calibration: LeanLoggerCalibration,
    private val mount: LeanLoggerMount,
    private val uprightOffsetDeg: Double,
) {
    private val filter = LeanFilter()
    private var lastUs: Long? = null

    fun update(s: LeanLoggerSample, speedMps: Double): Double {
        val bias = calibration.gyroBiasCounts
        val gx = (s.gx - bias[0]) / calibration.gyroLsbPerDps
        val gy = (s.gy - bias[1]) / calibration.gyroLsbPerDps
        val gz = (s.gz - bias[2]) / calibration.gyroLsbPerDps
        val ax = s.ax / calibration.accelLsbPerG
        // USB_REAR is the sign reference; USB_FORWARD turns the board half a turn about Z.
        val flip = if (mount == LeanLoggerMount.USB_REAR) 1.0 else -1.0
        val previous = lastUs
        lastUs = s.tUs
        val input = LeanInput(
            ay = -flip * ax,
            az = s.az / calibration.accelLsbPerG,
            rollRateDps = flip * gy,
            pitchRateDps = -flip * gx,
            yawRateDps = gz,
            speedMps = speedMps,
            dtSec = if (previous == null) 0.0 else (s.tUs - previous) / US_PER_SEC,
        )
        return filter.update(input) - uprightOffsetDeg
    }
}

package com.jellemax.detour.drive

import kotlin.time.Instant

/**
 * Turns the LeanLogger IMU sensor's BLE sample notifications into CSV rows.
 *
 * LeanLogger is a separate nRF52840 + MPU-6050 board that streams raw 100 Hz
 * accelerometer and gyro readings; lean is estimated from them offline, not
 * here. The rows match the column layout of that project's desktop logger
 * (`seq,timestamp_us,ax,…,temp,host_time_iso`), so one set of analysis scripts
 * reads a phone recording and a laptop recording alike.
 *
 * Packet, little-endian: `u16 seq`, then n × 18-byte samples of
 * `u32 t_us, i16 ax, ay, az, gx, gy, gz, temp`. n follows the negotiated MTU
 * (13 at 247, 1 at the default 23). A lost packet shows as a gap in `seq`;
 * nothing here counts it, because the CSV already carries every seq.
 */
class LeanLoggerStream {
    private var lastUs = -1L
    private var wraps = 0L

    /** The packet's samples with the device clock unwrapped; empty for a packet that is not whole samples. */
    fun samples(packet: ByteArray): List<LeanLoggerSample> {
        val body = packet.size - SEQ_BYTES
        if (body < SAMPLE_BYTES || body % SAMPLE_BYTES != 0) return emptyList()
        val seq = u16(packet, 0)
        return List(body / SAMPLE_BYTES) { i ->
            val o = SEQ_BYTES + i * SAMPLE_BYTES
            val us = u32(packet, o)
            // The device clock is a u32 of microseconds: it wraps every ~71.6 min.
            if (lastUs >= 0 && us < lastUs) wraps++
            lastUs = us
            fun v(k: Int) = i16(packet, o + 4 + 2 * k)
            LeanLoggerSample(seq, us + (wraps shl 32), v(0), v(1), v(2), v(3), v(4), v(5), v(6))
        }
    }

    /** One CSV row per sample; empty for a packet that is not whole samples. */
    fun rows(packet: ByteArray, hostTimeMs: Long): List<String> {
        val host = Instant.fromEpochMilliseconds(hostTimeMs).toString()
        return samples(packet).map { s ->
            "${s.seq},${s.tUs},${s.ax},${s.ay},${s.az},${s.gx},${s.gy},${s.gz},${s.temp},$host"
        }
    }

    companion object {
        const val CSV_HEADER = "seq,timestamp_us,ax,ay,az,gx,gy,gz,temp,host_time_iso"
        private const val SEQ_BYTES = 2
        private const val SAMPLE_BYTES = 18

        private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        private fun i16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()
        private fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
    }
}

/** One raw reading. [tUs] is the device clock, already unwrapped past its u32 rollover. */
data class LeanLoggerSample(
    val seq: Int,
    val tUs: Long,
    val ax: Int,
    val ay: Int,
    val az: Int,
    val gx: Int,
    val gy: Int,
    val gz: Int,
    val temp: Int,
)

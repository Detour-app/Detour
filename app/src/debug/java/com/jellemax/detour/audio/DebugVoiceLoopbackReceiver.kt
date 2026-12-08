package com.jellemax.detour.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import com.jellemax.detour.drive.RelayProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Push-to-talk's Opus path without a relay or a second phone (#1184): packets
 * go encode -> [RelayProtocol.buildVoiceFrame] -> the sender id the relay
 * would insert -> [RelayProtocol.parseVoiceFrame] -> decode. Logs the largest
 * voice frame seen against the relay's 4 KiB cap.
 *
 * Debug source set only, like the other receivers in `debug/`.
 *
 * ```
 * # synthetic: 60 s of tones and noise through the codecs, decoded and measured
 * adb shell am broadcast -n io.github.maxke24.detour.debug/com.jellemax.detour.audio.DebugVoiceLoopbackReceiver \
 *     --es mode tone
 *
 * # the mic, played back through a VoicePlayer (app in the foreground; mic granted)
 * adb shell am broadcast -n io.github.maxke24.detour.debug/com.jellemax.detour.audio.DebugVoiceLoopbackReceiver \
 *     --es mode mic --ei seconds 60
 *
 * adb logcat -s DebugVoiceLoopback VoicePlayer PushToTalk
 * ```
 */
class DebugVoiceLoopbackReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val seconds = intent.getIntExtra(EXTRA_SECONDS, DEFAULT_SECONDS).coerceIn(REPORT_EVERY_S, MAX_SECONDS)
        when (intent.getStringExtra(EXTRA_MODE) ?: MODE_TONE) {
            MODE_MIC -> {
                val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) scope.launch { micLoopback(seconds) } else Log.w(TAG, "RECORD_AUDIO not granted")
            }
            else -> scope.launch { toneLoopback(seconds) }
        }
    }

    /** Frames batches of five packets, as the shared relay client does, and
     *  returns what the receiving end would parse. */
    private class Wire {
        private val batch = ArrayList<ByteArray>()
        var maxFrameBytes = 0
        var frames = 0
        var packets = 0
        var maxPacketBytes = 0

        fun add(packet: ByteArray, deliver: (List<ByteArray>) -> Unit) {
            packets++
            maxPacketBytes = maxOf(maxPacketBytes, packet.size)
            batch += packet
            if (batch.size == PACKETS_PER_FRAME) flush(deliver)
        }

        fun flush(deliver: (List<ByteArray>) -> Unit) {
            if (batch.isEmpty()) return
            val up = RelayProtocol.buildVoiceFrame(GROUP_ID, batch.toList())
            batch.clear()
            if (up == null) {
                Log.e(TAG, "buildVoiceFrame refused a batch")
                return
            }
            frames++
            maxFrameBytes = maxOf(maxFrameBytes, up.size)
            // The relay's downstream frame: the sender id after the group id.
            val down = up.copyOfRange(0, UP_HEADER) + SENDER_ID_BYTES + up.copyOfRange(UP_HEADER, up.size)
            val voice = RelayProtocol.parseVoiceFrame(down)
            if (voice == null) Log.e(TAG, "parseVoiceFrame refused a frame") else deliver(voice.packets)
        }

        fun summary() = "frames=$frames packets=$packets maxPacketBytes=$maxPacketBytes " +
            "maxFrameBytes=$maxFrameBytes cap=${RelayProtocol.MAX_VOICE_FRAME_BYTES}"
    }

    private fun toneLoopback(seconds: Int) {
        val encoder = OpusEncoder.create() ?: run {
            Log.e(TAG, "no Opus encoder")
            return
        }
        val decoder = OpusDecoder.create() ?: run {
            Log.e(TAG, "no Opus decoder")
            encoder.release()
            return
        }
        val rate = encoder.sampleRate
        val wire = Wire()
        val segments = listOf(Segment.Tone(TONE_LOW_HZ), Segment.Tone(TONE_HIGH_HZ), Segment.Noise)
        val frameBytes = opusFrameBytes(rate)
        val framesPerSegment = seconds * MS_PER_SECOND / OPUS_FRAME_MS / segments.size
        Log.i(TAG, "tone: encoder rate=$rate, ${seconds}s, segments=$segments")
        val random = Random(SEED)
        var sampleIndex = 0L
        for (segment in segments) {
            val decoded = java.io.ByteArrayOutputStream()
            val deliver: (List<ByteArray>) -> Unit = { packets ->
                packets.forEach { p -> decoder.decode(p) { decoded.write(it) } }
            }
            repeat(framesPerSegment) {
                val pcm = ByteArray(frameBytes)
                for (i in 0 until frameBytes / 2) {
                    val t = sampleIndex++.toDouble() / rate
                    val v = when (segment) {
                        is Segment.Tone -> sin(2 * PI * segment.hz * t)
                        Segment.Noise -> random.nextDouble(-1.0, 1.0)
                    }
                    val s = (v * AMPLITUDE * Short.MAX_VALUE).toInt()
                    pcm[2 * i] = s.toByte()
                    pcm[2 * i + 1] = (s shr 8).toByte()
                }
                encoder.encode(pcm, pcm.size) { wire.add(it, deliver) }
            }
            wire.flush(deliver)
            report(segment, decoded.toByteArray(), decoder.sampleRate)
        }
        decoder.release()
        encoder.release()
        Log.i(TAG, "tone done: ${wire.summary()}")
    }

    /** Input amplitude [AMPLITUDE] full-scale is RMS -12.0 dBFS for a sine. */
    private fun report(segment: Segment, pcmBytes: ByteArray, rate: Int) {
        val samples = DoubleArray(pcmBytes.size / 2) {
            ((pcmBytes[2 * it + 1].toInt() shl 8) or (pcmBytes[2 * it].toInt() and 0xFF)).toShort() / 32768.0
        }
        // Skip the first 100 ms: codec start-up.
        val steady = samples.copyOfRange(minOf(samples.size, rate / 10), samples.size)
        val rms = sqrt(steady.sumOf { it * it } / steady.size.coerceAtLeast(1))
        val probes = listOf(TONE_LOW_HZ, OFF_TONE_HZ, TONE_HIGH_HZ).associateWith { goertzelDb(steady, rate, it) }
        Log.i(
            TAG,
            "decoded $segment: samples=${samples.size} rate=$rate rmsDbfs=${"%.1f".format(20 * log10(rms))} " +
                probes.entries.joinToString { "${it.key}Hz=${"%.1f".format(it.value)}dB" },
        )
    }

    private fun goertzelDb(x: DoubleArray, rate: Int, hz: Double): Double {
        val coeff = 2 * cos(2 * PI * hz / rate)
        var s1 = 0.0
        var s2 = 0.0
        for (v in x) {
            val s = v + coeff * s1 - s2
            s2 = s1
            s1 = s
        }
        val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2) / (x.size.toDouble() * x.size)
        return 10 * log10(power + 1e-20)
    }

    @SuppressLint("MissingPermission") // checked in onReceive
    private suspend fun micLoopback(seconds: Int) {
        val wire = Wire()
        val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var player = VoicePlayer(playerScope) {}
        val meter = OpusDecoder.create()
        var sumSquares = 0.0
        var count = 0L
        val deliver: (List<ByteArray>) -> Unit = { packets ->
            if (!player.offer(packets)) player = VoicePlayer(playerScope) {}.also { it.offer(packets) }
            packets.forEach { p ->
                meter?.decode(p) { pcm ->
                    for (i in 0 until pcm.size / 2) {
                        val s = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort() / 32768.0
                        sumSquares += s * s
                        count++
                    }
                }
            }
        }
        val token = PushToTalk.press()
        val started = PushToTalk.startCapture(token, onStart = {}) { packet -> synchronized(wire) { wire.add(packet, deliver) } }
        if (!started) {
            Log.e(TAG, "mic capture did not start")
            return
        }
        Log.i(TAG, "mic: ${seconds}s")
        repeat(seconds / REPORT_EVERY_S) {
            delay(REPORT_EVERY_S * 1_000L)
            synchronized(wire) {
                val rms = if (count > 0) sqrt(sumSquares / count) else 0.0
                Log.i(TAG, "mic ${(it + 1) * REPORT_EVERY_S}s: ${wire.summary()} decodedRmsDbfs=${"%.1f".format(20 * log10(rms + 1e-12))}")
                sumSquares = 0.0
                count = 0
            }
        }
        PushToTalk.stopCapture(token)
        synchronized(wire) { wire.flush(deliver) }
        player.finish()
        meter?.release()
        Log.i(TAG, "mic done: ${wire.summary()}")
    }

    private sealed interface Segment {
        data class Tone(val hz: Double) : Segment
        data object Noise : Segment
    }

    private companion object {
        const val TAG = "DebugVoiceLoopback"
        const val EXTRA_MODE = "mode"
        const val EXTRA_SECONDS = "seconds"
        const val MODE_TONE = "tone"
        const val MODE_MIC = "mic"
        const val DEFAULT_SECONDS = 60
        const val MAX_SECONDS = 300
        const val REPORT_EVERY_S = 5
        const val PACKETS_PER_FRAME = 5
        const val MS_PER_SECOND = 1_000
        const val UP_HEADER = 17
        const val AMPLITUDE = 0.354 // -12 dBFS RMS for a sine
        const val TONE_LOW_HZ = 440.0
        const val OFF_TONE_HZ = 2_500.0
        const val TONE_HIGH_HZ = 1_000.0
        const val SEED = 1184
        const val GROUP_ID = "11111111-2222-3333-4444-555555555555"
        val SENDER_ID_BYTES = ByteArray(16) { 0x66 }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

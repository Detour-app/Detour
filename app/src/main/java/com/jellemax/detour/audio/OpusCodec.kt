package com.jellemax.detour.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer

private const val MIME_OPUS = MediaFormat.MIMETYPE_AUDIO_OPUS

/** Speech at ~24 kbps: a 20 ms packet is ~60 bytes, so a five-packet voice
 *  frame is a few hundred bytes against the relay's 4 KiB cap. */
private const val BIT_RATE = 24_000

/** Capture rates in order of preference: 16 kHz is wideband speech and a
 *  third of 48 kHz's bytes; 48 kHz is the one every Opus encoder takes. */
private val CAPTURE_RATES = intArrayOf(16_000, OpusHeader.DECODE_SAMPLE_RATE)

/** How long a dequeue waits for a codec buffer. Short: the callers are the
 *  mic thread and a per-rider playback thread, and both would rather drop
 *  20 ms than stall. */
private const val DEQUEUE_TIMEOUT_US = 10_000L

/** How long [OpusDecoder.drainToEnd] waits for the end-of-stream buffer. */
private const val DRAIN_TIMEOUT_US = 100_000L

private const val MICROS_PER_SECOND = 1_000_000L

/** One 20 ms Opus frame, the packet duration BACKEND_SPEC §11.3 fixes. */
internal const val OPUS_FRAME_MS = 20

private const val MS_PER_SECOND = 1_000

internal const val BYTES_PER_SAMPLE = 2 // PCM16 mono

/** PCM bytes in one 20 ms frame at [sampleRate]. */
internal fun opusFrameBytes(sampleRate: Int): Int = sampleRate * OPUS_FRAME_MS / MS_PER_SECOND * BYTES_PER_SAMPLE

/**
 * The encoder format push-to-talk would use on this device, or `null` when it
 * has no Opus encoder at all. Android ships one from API 29; minSdk is 26, so
 * a rider on 26-28 can still listen ([OpusDecoder] exists further back) but not
 * talk.
 */
internal fun opusEncoderFormat(): MediaFormat? {
    val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    return CAPTURE_RATES.asSequence()
        .map { rate ->
            MediaFormat.createAudioFormat(MIME_OPUS, rate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            }
        }
        .firstOrNull { codecs.findEncoderForFormat(it) != null }
}

/**
 * A `MediaCodec` Opus encoder fed 16-bit mono PCM, emitting one Opus packet
 * per 20 ms. Not thread-safe: one thread (the mic's) owns it from [create] to
 * [release].
 */
internal class OpusEncoder private constructor(
    private val codec: MediaCodec,
    /** The rate the encoder took, which the mic must capture at. */
    val sampleRate: Int,
) {
    private val info = MediaCodec.BufferInfo()
    private var presentationUs = 0L

    /** Encodes [length] bytes of [pcm] and hands every finished packet to
     *  [sink]. A full input queue drops the rest of [pcm] rather than
     *  blocking the mic thread behind the codec. */
    fun encode(pcm: ByteArray, length: Int, sink: (ByteArray) -> Unit) {
        var offset = 0
        while (offset < length) {
            val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            val buffer = (if (index >= 0) codec.getInputBuffer(index) else null) ?: break
            buffer.clear()
            val count = minOf(buffer.remaining(), length - offset)
            buffer.put(pcm, offset, count)
            codec.queueInputBuffer(index, 0, count, presentationUs, 0)
            presentationUs += count / BYTES_PER_SAMPLE * MICROS_PER_SECOND / sampleRate
            offset += count
        }
        drain(sink)
    }

    private fun drain(sink: (ByteArray) -> Unit) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue // output format changed: nothing to hand on
            // The first buffers are OpusHead and the pre-skip/pre-roll values:
            // codec config, not voice. The decoder builds its own (OpusHeader).
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (!isConfig && info.size > 0) {
                codec.getOutputBuffer(index)?.let { sink(it.copyOut(info)) }
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        /** A started encoder, or `null` when this device has none (API < 29)
         *  or it refused to start. */
        fun create(): OpusEncoder? {
            val format = opusEncoderFormat() ?: return null
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: return null
            val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
            return runCatching {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                OpusEncoder(codec, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            }.onFailure { codec.release() }.getOrNull()
        }
    }
}

/**
 * A `MediaCodec` Opus decoder for one talker's packets, configured from
 * [OpusHeader] rather than anything on the wire. Output is 16-bit PCM at
 * whatever rate the decoder reports (48 kHz on every Android build so far).
 * Not thread-safe: one rider's playback thread owns it.
 */
internal class OpusDecoder private constructor(private val codec: MediaCodec) {
    private val info = MediaCodec.BufferInfo()
    private var presentationUs = 0L

    /** The decoder's output rate; read it inside a sink call. */
    var sampleRate: Int = OpusHeader.DECODE_SAMPLE_RATE
        private set

    /** Decodes one packet and hands any PCM that is ready to [sink]. No free
     *  input buffer within [DEQUEUE_TIMEOUT_US] drops the packet: a gap is
     *  better than a talker falling ever further behind. */
    fun decode(packet: ByteArray, sink: (ByteArray) -> Unit) {
        val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (index >= 0) {
            val buffer = codec.getInputBuffer(index)
            if (buffer != null && buffer.capacity() >= packet.size) {
                buffer.clear()
                buffer.put(packet)
                codec.queueInputBuffer(index, 0, packet.size, presentationUs, 0)
            } else {
                codec.queueInputBuffer(index, 0, 0, presentationUs, 0)
            }
            presentationUs += OPUS_FRAME_MS * MICROS_PER_SECOND / MS_PER_SECOND
        }
        drain(sink, 0, untilEnd = false)
    }

    /** Signals end of stream and hands over the PCM still inside the codec. */
    fun drainToEnd(sink: (ByteArray) -> Unit) {
        val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (index < 0) return
        codec.queueInputBuffer(index, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(sink, DRAIN_TIMEOUT_US, untilEnd = true)
    }

    private fun drain(sink: (ByteArray) -> Unit, timeoutUs: Long, untilEnd: Boolean) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else if (index >= 0 && handOut(index, sink) && untilEnd) {
                return
            }
        }
    }

    /** Hands output buffer [index] to [sink] and releases it; `true` when it
     *  was the end of the stream. */
    private fun handOut(index: Int, sink: (ByteArray) -> Unit): Boolean {
        if (info.size > 0) codec.getOutputBuffer(index)?.let { sink(it.copyOut(info)) }
        codec.releaseOutputBuffer(index, false)
        return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        /** A started mono decoder, or `null` when the device has no Opus
         *  decoder. OpusHead's input rate is informational (RFC 7845 §5.1) and
         *  the talker's is not on the wire, so it names the preferred one. */
        fun create(): OpusDecoder? {
            val format = decoderFormat()
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) ?: return null
            val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
            return runCatching {
                codec.configure(format, null, null, 0)
                codec.start()
                OpusDecoder(codec).also {
                    it.sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
            }.onFailure { codec.release() }.getOrNull()
        }
    }
}

/** Mono Opus at 48 kHz with the `csd-0`/`csd-1`/`csd-2` Android's decoder
 *  needs, from [OpusHeader]. */
private fun decoderFormat(): MediaFormat {
    val head = OpusHeader.identificationHeader(1, OpusHeader.PRE_SKIP_SAMPLES, CAPTURE_RATES.first())
    val preSkip = OpusHeader.nanosLittleEndian(OpusHeader.preSkipNanos(OpusHeader.PRE_SKIP_SAMPLES))
    val preRoll = OpusHeader.nanosLittleEndian(OpusHeader.SEEK_PRE_ROLL_NS)
    return MediaFormat.createAudioFormat(MIME_OPUS, OpusHeader.DECODE_SAMPLE_RATE, 1).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(head))
        setByteBuffer("csd-1", ByteBuffer.wrap(preSkip))
        setByteBuffer("csd-2", ByteBuffer.wrap(preRoll))
    }
}

private fun ByteBuffer.copyOut(info: MediaCodec.BufferInfo): ByteArray {
    position(info.offset)
    limit(info.offset + info.size)
    return ByteArray(info.size).also { get(it) }
}

package com.jellemax.detour.audio

/**
 * The codec-specific data an Android Opus decoder needs before its first
 * packet, built locally from the stream parameters push-to-talk always uses
 * rather than sent over the wire (BACKEND_SPEC §11.3 carries bare packets).
 *
 * Pure bytes, so it is tested on the JVM. It stays in `app/` rather than
 * `shared/` because its only consumer is `MediaCodec`'s `csd-0`/`csd-1`/
 * `csd-2` contract; iOS has no equivalent of that contract.
 */
internal object OpusHeader {

    /** Opus always decodes at 48 kHz; RFC 7845 counts pre-skip in these samples. */
    const val DECODE_SAMPLE_RATE = 48_000

    /** libopus's encoder lookahead at 48 kHz (6.5 ms), what `opusenc` writes
     *  as pre-skip. Every press starts a fresh encoder, so every burst starts
     *  with this much priming. */
    const val PRE_SKIP_SAMPLES = 312

    /** RFC 7845 §4.6: decode at least 80 ms before a seek target. */
    const val SEEK_PRE_ROLL_NS = 80_000_000L

    private const val NANOS_PER_SECOND = 1_000_000_000L
    private const val VERSION: Byte = 1
    private const val HEAD_BYTES = 19
    private const val CHANNEL_MAPPING_FAMILY_0: Byte = 0
    private val MAGIC = "OpusHead".encodeToByteArray()

    /**
     * The RFC 7845 §5.1 identification header (`csd-0`): magic `OpusHead`,
     * version 1, [channels], [preSkip] (u16 LE, 48 kHz samples),
     * [inputSampleRate] (u32 LE, informational), output gain 0 (s16 LE) and
     * channel mapping family 0. Family 0 allows one or two channels only.
     */
    fun identificationHeader(channels: Int, preSkip: Int, inputSampleRate: Int): ByteArray {
        require(channels in 1..2) { "mapping family 0 is mono or stereo" }
        require(preSkip in 0..0xFFFF) { "pre-skip is a u16" }
        require(inputSampleRate > 0) { "input sample rate must be positive" }
        val out = ByteArray(HEAD_BYTES)
        MAGIC.copyInto(out)
        out[8] = VERSION
        out[9] = channels.toByte()
        putLittleEndian(out, offset = 10, value = preSkip.toLong(), bytes = 2)
        putLittleEndian(out, offset = 12, value = inputSampleRate.toLong(), bytes = 4)
        // 16-17: output gain 0, already zero.
        out[HEAD_BYTES - 1] = CHANNEL_MAPPING_FAMILY_0
        return out
    }

    /** [samples] at 48 kHz as nanoseconds: `csd-1` wants the pre-skip this way. */
    fun preSkipNanos(samples: Int): Long = samples * NANOS_PER_SECOND / DECODE_SAMPLE_RATE

    /** [nanos] as the 8-byte little-endian value `csd-1`/`csd-2` carry. */
    fun nanosLittleEndian(nanos: Long): ByteArray =
        ByteArray(Long.SIZE_BYTES).also { putLittleEndian(it, offset = 0, value = nanos, bytes = Long.SIZE_BYTES) }

    private fun putLittleEndian(out: ByteArray, offset: Int, value: Long, bytes: Int) {
        for (i in 0 until bytes) out[offset + i] = (value ushr (i * Byte.SIZE_BITS)).toByte()
    }
}

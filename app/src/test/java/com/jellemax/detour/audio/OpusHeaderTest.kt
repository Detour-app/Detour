package com.jellemax.detour.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** [OpusHeader] against the byte layouts of RFC 7845 §5.1 and Android's
 *  `csd-1`/`csd-2` (8-byte little-endian nanoseconds). */
class OpusHeaderTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `identification header matches the RFC 7845 layout for push-to-talk's stream`() {
        val head = OpusHeader.identificationHeader(channels = 1, preSkip = 312, inputSampleRate = 16_000)

        assertArrayEquals(
            bytes(
                'O'.code, 'p'.code, 'u'.code, 's'.code, 'H'.code, 'e'.code, 'a'.code, 'd'.code,
                0x01, // version
                0x01, // channel count
                0x38, 0x01, // pre-skip 312, u16 LE
                0x80, 0x3E, 0x00, 0x00, // input sample rate 16000, u32 LE
                0x00, 0x00, // output gain 0
                0x00, // mapping family 0
            ),
            head,
        )
    }

    @Test
    fun `wide fields are little-endian across every byte`() {
        val head = OpusHeader.identificationHeader(channels = 2, preSkip = 0xABCD, inputSampleRate = 48_000)

        assertEquals(19, head.size)
        assertEquals(2, head[9].toInt())
        assertArrayEquals(bytes(0xCD, 0xAB), head.copyOfRange(10, 12))
        assertArrayEquals(bytes(0x80, 0xBB, 0x00, 0x00), head.copyOfRange(12, 16))
    }

    @Test
    fun `mapping family 0 refuses more than two channels and out-of-range pre-skip`() {
        assertThrows(IllegalArgumentException::class.java) {
            OpusHeader.identificationHeader(channels = 3, preSkip = 312, inputSampleRate = 16_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpusHeader.identificationHeader(channels = 1, preSkip = 0x10000, inputSampleRate = 16_000)
        }
    }

    @Test
    fun `pre-skip converts from 48 kHz samples to nanoseconds`() {
        assertEquals(6_500_000L, OpusHeader.preSkipNanos(312))
    }

    @Test
    fun `csd nanoseconds are 8 bytes little-endian`() {
        // 80 ms seek pre-roll = 80_000_000 ns = 0x04C4B400
        assertArrayEquals(
            bytes(0x00, 0xB4, 0xC4, 0x04, 0x00, 0x00, 0x00, 0x00),
            OpusHeader.nanosLittleEndian(OpusHeader.SEEK_PRE_ROLL_NS),
        )
        assertArrayEquals(
            bytes(0xA0, 0x2E, 0x63, 0x00, 0x00, 0x00, 0x00, 0x00),
            OpusHeader.nanosLittleEndian(6_500_000L),
        )
    }
}

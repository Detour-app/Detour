package com.jellemax.detour.drive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The LeanLogger packet layout, byte for byte. Packets are built from literals
 * the way the firmware packs them, so a change to either side shows here.
 */
class LeanLoggerStreamTest {
    private fun packet(seq: Int, vararg timesUs: Long): ByteArray {
        val out = mutableListOf<Byte>()
        fun le(v: Long, n: Int) = repeat(n) { out += (v shr (8 * it)).toByte() }
        le(seq.toLong(), 2)
        for (t in timesUs) {
            le(t, 4)
            // ax ay az gx gy gz temp; negatives check the sign of i16
            for (v in longArrayOf(8192, -1, 0, 32767, -32768, 65, -1234)) le(v, 2)
        }
        return out.toByteArray()
    }

    @Test
    fun aSampleBecomesOneRowInTheDesktopLoggerLayout() {
        val rows = LeanLoggerStream().rows(packet(7, 1000), hostTimeMs = 0)
        assertEquals(listOf("7,1000,8192,-1,0,32767,-32768,65,-1234,1970-01-01T00:00:00Z"), rows)
        assertEquals(10, LeanLoggerStream.CSV_HEADER.split(",").size)
    }

    @Test
    fun theU32ClockIsUnwrappedAcrossPackets() {
        val s = LeanLoggerStream()
        val a = s.rows(packet(65535, 4_294_967_000L, 4_294_967_200L), 0)
        val b = s.rows(packet(0, 100), 0)
        assertEquals(listOf("4294967000", "4294967200"), a.map { it.split(",")[1] })
        assertEquals("4294967396", b.single().split(",")[1])  // 2^32 + 100
        assertEquals("0", b.single().split(",")[0])
    }

    @Test
    fun aPacketThatIsNotWholeSamplesIsDropped() {
        val s = LeanLoggerStream()
        assertTrue(s.rows(ByteArray(2), 0).isEmpty())
        assertTrue(s.rows(packet(1, 5).copyOf(19), 0).isEmpty())
        assertEquals(13, s.rows(packet(2, *LongArray(13) { it.toLong() }), 0).size)  // MTU 247
    }
}

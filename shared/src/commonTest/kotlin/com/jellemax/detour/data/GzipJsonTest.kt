package com.jellemax.detour.data

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import okio.ByteString
import okio.GzipSource
import okio.Sink
import okio.Timeout
import okio.buffer
import okio.use
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The gzipped JSON request body ([Http.gzip], [writeJson]): the same bytes the
 * whole-String encode put on the wire, without ever building that String (#1291).
 */
class GzipJsonTest {

    private fun payload(lines: Int): JsonObject = buildJsonObject {
        put("traces", buildJsonArrayOfStrings(List(lines) { "[[51.05$it,3.72,1700000000$it,42.5,null]]" }))
        put("deletedTripStartTimes", buildJsonArrayOfLongs(listOf(0L, Long.MAX_VALUE)))
        put("title", "quote \" slash \\ / newline \n tab \t control \u0001 é € \uD83C\uDFCD lone \uD83C.")
        put("topSpeedKmh", 101.88000000000001)
        put("shareFog", true)
        put("nothing", JsonNull)
        put("empty", buildJsonObject {})
    }

    private fun gunzip(bytes: ByteArray): ByteString =
        GzipSource(Buffer().write(bytes)).buffer().readByteString()

    @Test
    fun theBodyUnzipsToTheBytesTheStringEncodeProduced() {
        val body = payload(lines = 2_000)
        val before = Buffer().writeUtf8(body.string()).readByteString()
        assertEquals(before, gunzip(Http.gzip(body)))
    }

    @Test
    fun aLargeBodyReachesTheSinkInPieces() {
        val body = payload(lines = 20_000)
        val sink = LargestWrite()
        sink.buffer().use { it.writeJson(body) }
        assertEquals(Buffer().writeUtf8(body.string()).size, sink.total)
        assertTrue(
            sink.largest <= 64 * 1024,
            "one write carried ${sink.largest} of ${sink.total} bytes: the body was built whole (#1291 OOM)",
        )
    }

    /** Discards what it is given, keeping the total and the largest single write. */
    private class LargestWrite : Sink {
        var total = 0L
        var largest = 0L

        override fun write(source: Buffer, byteCount: Long) {
            source.skip(byteCount)
            total += byteCount
            largest = maxOf(largest, byteCount)
        }

        override fun flush() = Unit
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }
}

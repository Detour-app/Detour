package com.jellemax.detour.data

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Covers the #1065 heap breadcrumb: the detail a HEAP line carries, the
 * trip it reads its duration and point count from, and the cadence that keeps
 * a long trip from flooding the bounded event log.
 */
class HeapLogTest {

    private val now = 1_790_000_000_000L
    private val minute = 60_000L
    private val mb = 1024L * 1024L
    private val lines = ArrayList<String>()

    @BeforeTest
    fun install() {
        HeapLog.onTripEnd()
        EventLog.sink = { lines.add(it) }
    }

    @AfterTest
    fun clearSink() {
        EventLog.sink = null
        HeapLog.onTripEnd()
    }

    @Test
    fun detailOutsideATripSaysSo() {
        assertEquals(
            "used=187MB max=256MB trip=- pts=- hist=-",
            HeapLog.detail(now, usedBytes = 187 * mb + 5, maxBytes = 256 * mb, storedPoints = null),
        )
    }

    @Test
    fun detailInATripCarriesMinutesPointsAndHistory() {
        HeapLog.onTripBegin(now)
        repeat(3) { HeapLog.onTracePoint() }
        assertEquals(
            "used=12MB max=512MB trip=95min pts=3 hist=48210",
            HeapLog.detail(now + 95 * minute + 59_999, 12 * mb, 512 * mb, storedPoints = 48_210),
        )
    }

    @Test
    fun aNewTripStartsItsCountAgain() {
        HeapLog.onTripBegin(now)
        repeat(5) { HeapLog.onTracePoint() }
        HeapLog.onTripEnd()
        HeapLog.onTracePoint()
        HeapLog.onTripBegin(now + minute)
        HeapLog.onTracePoint()
        assertTrue(HeapLog.detail(now + minute, 0, 0, null).contains(" pts=1 "))
    }

    @Test
    fun detailSurvivesTheScrubWhole() {
        HeapLog.onTripBegin(now)
        val detail = HeapLog.detail(now + 600 * minute, 511 * mb, 512 * mb, Int.MAX_VALUE)
        assertEquals(detail, EventLog.scrub(detail))
        assertTrue(detail.length <= EventLog.DETAIL_MAX_CHARS)
    }

    @Test
    fun recordWritesOneHeapLine() {
        HeapLog.record(now, 100 * mb, 256 * mb, null)
        assertEquals(1, lines.size)
        assertTrue(lines.single().endsWith(" HEAP used=100MB max=256MB trip=- pts=- hist=-"), lines.single())
    }

    @Test
    fun aTripSamplesOnItsFirstFixThenEveryTenMinutes() {
        assertFalse(HeapLog.sampleDue(now), "no trip, no periodic sample")
        HeapLog.onTripBegin(now)
        assertTrue(HeapLog.sampleDue(now + 1_000))
        assertFalse(HeapLog.sampleDue(now + 2_000))
        assertFalse(HeapLog.sampleDue(now + 1_000 + HeapLog.SAMPLE_EVERY_MS - 1))
        assertTrue(HeapLog.sampleDue(now + 1_000 + HeapLog.SAMPLE_EVERY_MS))
        assertFalse(HeapLog.sampleDue(now + 1_000 + HeapLog.SAMPLE_EVERY_MS + 1))
    }

    @Test
    fun aDayLongTripStaysASmallShareOfTheLog() {
        HeapLog.onTripBegin(now)
        var bytes = 0
        var t = now
        while (t < now + EventLog.KEEP_MS) {
            if (HeapLog.sampleDue(t)) bytes += EventLog.line(t, EventKind.HEAP, HeapLog.detail(t, 0, 0, 0)).length + 1
            t += 1_000
        }
        assertTrue(bytes < EventLog.MAX_BYTES / 16, "$bytes bytes")
    }
}

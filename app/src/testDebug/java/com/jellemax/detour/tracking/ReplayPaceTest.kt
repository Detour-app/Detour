package com.jellemax.detour.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayPaceTest {

    /** Wall time at which each of [fixes] fixes goes out, when delivering fix i costs [workMs] of i. */
    private fun deliveries(factor: Int, fixes: Int, workMs: (Int) -> Long): List<Long> {
        val pace = ReplayPace(START_MS, INTERVAL_MS, factor)
        var now = START_MS
        return (0 until fixes).map { i ->
            now.also { now += workMs(i); now += pace.waitMs(i + 1, now) }
        }
    }

    @Test
    fun workPerFixDoesNotSlowTheReplay() {
        val at = deliveries(factor = 5, fixes = 3_000) { 30L }
        assertEquals(START_MS + 2_999 * 200L, at.last())
    }

    @Test
    fun aFactorThatDoesNotDivideTheIntervalDoesNotDrift() {
        val at = deliveries(factor = 7, fixes = 7_001) { 0L }
        assertEquals(START_MS + 1_000_000L, at.last())
    }

    @Test
    fun aStallIsCaughtUpWithoutABurst() {
        val at = deliveries(factor = 5, fixes = 40) { if (it == 10) 1_000L else 0L }
        assertTrue(at.zipWithNext { a, b -> b - a }.all { it >= 100L })
        assertEquals(START_MS + 39 * 200L, at.last())
    }

    private companion object {
        const val START_MS = 5_000L
        const val INTERVAL_MS = 1_000L
    }
}

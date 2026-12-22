package com.jellemax.detour.presentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LeanGaugeStateTest {
    private val ridingMps = LeanGaugeTracker.MIN_PEAK_SPEED_MPS

    @Test
    fun nullBeforeFirstSample() {
        assertNull(LeanGaugeTracker().state(0))
    }

    @Test
    fun roundsToWholeDegrees() {
        val t = LeanGaugeTracker()
        t.onSample(23.6, ridingMps, 0)
        assertEquals(24, t.state(0)?.leanDeg)
        t.onSample(-23.4, ridingMps, 10)
        assertEquals(-23, t.state(10)?.leanDeg)
    }

    @Test
    fun peaksNeedRidingSpeed() {
        val t = LeanGaugeTracker()
        t.onSample(40.0, 2.9, 0)
        val slow = assertNotNull(t.state(0))
        assertEquals(0, slow.maxRightDeg)
        assertEquals(0, slow.maxLeftDeg)
        t.onSample(35.0, 3.0, 10)
        assertEquals(35, t.state(10)?.maxRightDeg)
    }

    @Test
    fun leftAndRightPeaksAreSeparate() {
        val t = LeanGaugeTracker()
        t.onSample(-38.0, 10.0, 0)
        t.onSample(41.0, 10.0, 10)
        t.onSample(5.0, 10.0, 20)
        val s = assertNotNull(t.state(20))
        assertEquals(38, s.maxLeftDeg)
        assertEquals(41, s.maxRightDeg)
    }

    @Test
    fun staleSampleMarksLost() {
        val t = LeanGaugeTracker()
        t.onSample(12.0, 10.0, 0)
        assertFalse(assertNotNull(t.state(499)).lost)
        val lost = assertNotNull(t.state(500))
        assertTrue(lost.lost)
        assertEquals(12, lost.leanDeg)
    }

    @Test
    fun freshLeanDegNullWhenStale() {
        val t = LeanGaugeTracker()
        t.onSample(12.5, 10.0, 0)
        assertEquals(12.5, t.freshLeanDeg(499))
        assertNull(t.freshLeanDeg(500))
    }

    @Test
    fun resetClearsPeaks() {
        val t = LeanGaugeTracker()
        t.onSample(30.0, 10.0, 0)
        t.reset()
        assertNull(t.state(0))
        t.onSample(5.0, 10.0, 0)
        assertEquals(5, t.state(0)?.maxRightDeg)  // not the old 30
    }

    @Test
    fun nonFiniteSampleIsIgnored() {
        val t = LeanGaugeTracker()
        t.onSample(Double.NaN, ridingMps, 0)
        assertNull(t.state(0))
        t.onSample(10.0, ridingMps, 0)
        t.onSample(Double.POSITIVE_INFINITY, ridingMps, 10)
        t.onSample(Double.NaN, ridingMps, 20)
        val s = assertNotNull(t.state(20))
        assertEquals(10, s.leanDeg)
        assertEquals(10, s.maxRightDeg)
    }
}

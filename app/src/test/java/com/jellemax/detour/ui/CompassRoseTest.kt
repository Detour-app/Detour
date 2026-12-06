package com.jellemax.detour.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [compassIndexAt]: which of Any + the eight wedges a tap on the rose selects. */
class CompassRoseTest {
    private fun at(dx: Float, dy: Float) = compassIndexAt(dx, dy, centre = 32f, inner = 52f, outer = 100f)

    @Test
    fun centreIsAny() = assertEquals(0, at(0f, 20f))

    @Test
    fun cardinalAndDiagonalWedges() {
        assertEquals(1, at(0f, -76f))
        assertEquals(2, at(54f, -54f))
        assertEquals(3, at(76f, 0f))
        assertEquals(4, at(54f, 54f))
        assertEquals(5, at(0f, 76f))
        assertEquals(6, at(-54f, 54f))
        assertEquals(7, at(-76f, 0f))
        assertEquals(8, at(-54f, -54f))
    }

    @Test
    fun northWedgeSpansBothSidesOfZero() {
        assertEquals(1, at(-20f, -76f))
        assertEquals(1, at(20f, -76f))
    }

    @Test
    fun gapAndCornersAreNothing() {
        assertNull(at(0f, -42f))
        assertNull(at(80f, 80f))
    }
}

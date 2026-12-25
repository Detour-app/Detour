package com.jellemax.detour.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which cover a display gets when it subscribes, and when a cover is worth encoding (#1288). */
class TrackCoverTest {

    private val cover = TrackCover()
    private val jpeg = byteArrayOf(1, 2, 3)

    @Test
    fun `a cover that was not stored is asked for again on the next tick`() {
        assertTrue(cover.needsCover("a"))
        assertTrue(cover.needsCover("a"))
    }

    @Test
    fun `a stored cover is kept for replay and not asked for again`() {
        cover.needsCover("a")
        assertTrue(cover.store("a", jpeg))

        assertFalse(cover.needsCover("a"))
        assertSame(jpeg, cover.jpeg)
    }

    @Test
    fun `a new track drops the old cover before its own has loaded`() {
        cover.needsCover("a")
        cover.store("a", jpeg)

        assertTrue(cover.needsCover("b"))
        assertNull(cover.jpeg)
    }

    @Test
    fun `a cover that cannot be encoded is not retried until the track changes`() {
        cover.needsCover("a")
        assertFalse(cover.store("a", null))

        assertFalse(cover.needsCover("a"))
        assertNull(cover.jpeg)
        assertTrue(cover.needsCover("b"))
    }

    @Test
    fun `switching the display off and on mid-track asks for the cover again`() {
        cover.needsCover("a")
        cover.store("a", jpeg)
        cover.clear()

        assertNull(cover.jpeg)
        assertTrue(cover.needsCover("a"))
    }

    @Test
    fun `a cover encoded for a track that has since gone is not stored`() {
        cover.needsCover("a")
        cover.needsCover("b")
        assertFalse(cover.store("a", jpeg))
        assertNull(cover.jpeg)

        cover.clear()
        assertFalse(cover.store("b", jpeg))
        assertNull(cover.jpeg)
    }
}

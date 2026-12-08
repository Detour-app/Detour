package com.jellemax.detour.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TalkGate] under the orders a quick tap can produce when start and stop
 *  run as separate background jobs. */
class TalkGateTest {

    private val gate = TalkGate()

    @Test
    fun `a held press commits`() {
        val token = gate.press()

        assertEquals("live", gate.commitIfWanted(token) { "live" })
    }

    @Test
    fun `a release that lands while the mic is opening stops the commit`() {
        val token = gate.press()
        assertTrue(gate.isWanted(token)) // start checked, then went off to open the mic
        gate.release(token)

        var ran = false
        assertNull(gate.commitIfWanted(token) { ran = true })
        assertFalse(ran)
    }

    @Test
    fun `a release that runs before start even begins leaves nothing to start`() {
        val token = gate.press()
        gate.release(token)

        assertFalse(gate.isWanted(token))
    }

    @Test
    fun `a stale release from the previous press does not cancel the next`() {
        val first = gate.press()
        val second = gate.press()
        gate.release(first)

        assertTrue(gate.isWanted(second))
        assertFalse(gate.isWanted(first))
    }

    @Test
    fun `a release with no token cancels whatever press is current`() {
        val token = gate.press()
        gate.release(null)

        assertFalse(gate.isWanted(token))
    }

    @Test
    fun `a superseded press cannot commit`() {
        val first = gate.press()
        gate.press()

        assertNull(gate.commitIfWanted(first) { "live" })
    }
}

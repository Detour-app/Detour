package com.jellemax.detour.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/** [CommsAudioGate]: communication audio held only while voice is happening,
 *  released after [COMMS_AUDIO_HOLD_MS] of quiet, never held after close. */
class CommsAudioGateTest {

    private val calls = mutableListOf<String>()
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val gate = CommsAudioGate(
        acquire = { calls += "acquire" },
        release = { calls += "release" },
        schedule = { delayMs, block -> scheduled += delayMs to block },
    )

    private fun runScheduled() {
        val due = scheduled.toList()
        scheduled.clear()
        due.forEach { it.second() }
    }

    @Test
    fun `nothing is taken while nobody talks`() {
        gate.setPeersTalking(false)
        gate.setLocalTalking(false)

        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `talking acquires at once and releases only after the hold`() {
        gate.setLocalTalking(true)
        assertEquals(listOf("acquire"), calls)

        gate.setLocalTalking(false)
        assertEquals(listOf("acquire"), calls)
        assertEquals(listOf(COMMS_AUDIO_HOLD_MS), scheduled.map { it.first })

        runScheduled()
        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `voice within the hold keeps the audio without a second acquire`() {
        gate.setPeersTalking(true)
        gate.setPeersTalking(false)
        gate.setLocalTalking(true) // a reply inside the hold

        runScheduled() // the first release is stale now
        assertEquals(listOf("acquire"), calls)

        gate.setLocalTalking(false)
        runScheduled()
        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `a playing burst keeps the audio after its ptt_end`() {
        gate.setPeersTalking(true)
        gate.playerStarted()
        gate.setPeersTalking(false)

        assertEquals(emptyList<Long>(), scheduled.map { it.first })

        gate.playerDone()
        runScheduled()
        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `frames that beat ptt_start acquire through the player`() {
        gate.playerStarted()
        assertEquals(listOf("acquire"), calls)

        gate.setPeersTalking(true)
        gate.playerDone()
        assertEquals(emptyList<Long>(), scheduled.map { it.first })
    }

    @Test
    fun `an extra playerDone does not go negative`() {
        gate.playerDone()
        gate.playerStarted()

        assertEquals(listOf("acquire"), calls)
        gate.playerDone()
        runScheduled()
        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `close releases at once and ignores everything after`() {
        gate.setLocalTalking(true)
        gate.close()
        assertEquals(listOf("acquire", "release"), calls)

        gate.setPeersTalking(true)
        gate.close()
        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `a release pending at close does not run twice`() {
        gate.setLocalTalking(true)
        gate.setLocalTalking(false)
        gate.close()
        runScheduled()

        assertEquals(listOf("acquire", "release"), calls)
    }

    @Test
    fun `step table`() {
        assertEquals(CommsAudioStep.ACQUIRE, commsAudioStep(wanted = true, held = false, releasePending = false))
        assertEquals(CommsAudioStep.CANCEL_RELEASE, commsAudioStep(wanted = true, held = true, releasePending = true))
        assertEquals(CommsAudioStep.NONE, commsAudioStep(wanted = true, held = true, releasePending = false))
        assertEquals(
            CommsAudioStep.SCHEDULE_RELEASE,
            commsAudioStep(wanted = false, held = true, releasePending = false),
        )
        assertEquals(CommsAudioStep.NONE, commsAudioStep(wanted = false, held = true, releasePending = true))
        assertEquals(CommsAudioStep.NONE, commsAudioStep(wanted = false, held = false, releasePending = false))
    }
}

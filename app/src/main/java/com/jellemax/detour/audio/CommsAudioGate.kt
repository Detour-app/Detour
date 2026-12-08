package com.jellemax.detour.audio

/** How long communication audio stays held after the last voice ends, so a
 *  quick back-and-forth doesn't flap the mode, the route or a Bluetooth SCO
 *  link between bursts. */
internal const val COMMS_AUDIO_HOLD_MS = 1_500L

/** Whether push-to-talk needs communication audio (focus, mode, route) right
 *  now: this rider is transmitting, a peer has said `ptt_start`, or a peer's
 *  burst is still playing out (including frames that beat their
 *  `ptt_start`, and the tail after their `ptt_end`). */
internal fun commsAudioWanted(localTalking: Boolean, peersTalking: Boolean, playingTalkers: Int): Boolean =
    localTalking || peersTalking || playingTalkers > 0

internal enum class CommsAudioStep { ACQUIRE, CANCEL_RELEASE, SCHEDULE_RELEASE, NONE }

/** What to do with communication audio given whether it is [wanted], already
 *  [held], and whether a delayed release is [releasePending]. Acquire at
 *  once; release only after [COMMS_AUDIO_HOLD_MS] of nobody wanting it. */
internal fun commsAudioStep(wanted: Boolean, held: Boolean, releasePending: Boolean): CommsAudioStep = when {
    wanted && !held -> CommsAudioStep.ACQUIRE
    wanted && releasePending -> CommsAudioStep.CANCEL_RELEASE
    !wanted && held && !releasePending -> CommsAudioStep.SCHEDULE_RELEASE
    else -> CommsAudioStep.NONE
}

/**
 * Holds communication audio only while voice is actually happening, per
 * [commsAudioWanted] and [commsAudioStep]. Every input change acquires
 * synchronously on the caller's thread, so the mode and route are in place
 * before the caller opens its `AudioRecord` or `AudioTrack`; releases go
 * through [schedule] after the hold. [close] releases at once and ignores
 * everything after it.
 *
 * In `app/`, not `commonMain`: its only consumer is Android's voice path
 * (iOS has none), and it relies on JVM `@Synchronized` across the mic,
 * collector and release threads.
 */
internal class CommsAudioGate(
    private val acquire: () -> Unit,
    private val release: () -> Unit,
    private val schedule: (delayMs: Long, block: () -> Unit) -> Unit,
) {
    private var localTalking = false
    private var peersTalking = false
    private var playingTalkers = 0
    private var held = false
    private var closed = false

    /** Bumped by every acquire, cancel and close: a scheduled release that
     *  finds a newer generation is stale and does nothing. */
    private var generation = 0L
    private var pendingRelease: Long? = null

    @Synchronized
    fun setLocalTalking(talking: Boolean) {
        localTalking = talking
        reconcile()
    }

    @Synchronized
    fun setPeersTalking(talking: Boolean) {
        peersTalking = talking
        reconcile()
    }

    @Synchronized
    fun playerStarted() {
        playingTalkers++
        reconcile()
    }

    @Synchronized
    fun playerDone() {
        playingTalkers = maxOf(0, playingTalkers - 1)
        reconcile()
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        generation++
        pendingRelease = null
        if (held) {
            held = false
            release()
        }
    }

    private fun reconcile() {
        if (closed) return
        val wanted = commsAudioWanted(localTalking, peersTalking, playingTalkers)
        when (commsAudioStep(wanted, held, pendingRelease != null)) {
            CommsAudioStep.ACQUIRE -> {
                generation++
                held = true
                acquire()
            }
            CommsAudioStep.CANCEL_RELEASE -> {
                generation++
                pendingRelease = null
            }
            CommsAudioStep.SCHEDULE_RELEASE -> {
                val ticket = ++generation
                pendingRelease = ticket
                schedule(COMMS_AUDIO_HOLD_MS) { releaseIfStill(ticket) }
            }
            CommsAudioStep.NONE -> Unit
        }
    }

    @Synchronized
    private fun releaseIfStill(ticket: Long) {
        if (closed || pendingRelease != ticket || ticket != generation) return
        pendingRelease = null
        held = false
        release()
    }
}

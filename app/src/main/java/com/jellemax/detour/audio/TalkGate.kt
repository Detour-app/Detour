package com.jellemax.detour.audio

/**
 * The rider's intent to talk, recorded when the button goes down so that the
 * slow mic setup and the release can run on other threads in any order.
 *
 * [press] runs on the gesture's own thread and hands out a token. Opening the
 * mic for that token only goes live through [commitIfWanted], which checks
 * the press is still the latest one and not released yet, under the same lock
 * [release] takes. So a quick tap whose release lands first, or lands while
 * the mic is still opening, never leaves a mic streaming, and a stale release
 * from an earlier press cannot cancel the next one.
 */
internal class TalkGate {

    private var generation = 0L
    private var wanted = false

    /** The button went down: a new press, superseding any earlier one. */
    @Synchronized
    fun press(): Long {
        generation++
        wanted = true
        return generation
    }

    /** The press [token] ended, or, with `null`, whatever press is current
     *  (the screen going away). A token from an earlier press does nothing. */
    @Synchronized
    fun release(token: Long?) {
        if (token == null || token == generation) wanted = false
    }

    /** Whether [token] is the current press and still held. */
    @Synchronized
    fun isWanted(token: Long): Boolean = wanted && token == generation

    /** Runs [block] under the gate's lock if [token] is still wanted, and
     *  returns its result; `null` (and [block] not run) otherwise. */
    @Synchronized
    fun <T : Any> commitIfWanted(token: Long, block: () -> T): T? = if (isWanted(token)) block() else null

    /** Runs [block] under the gate's lock, so it can't interleave a commit. */
    @Synchronized
    fun <T> locked(block: () -> T): T = block()
}

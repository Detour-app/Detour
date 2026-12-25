package com.jellemax.detour.tracking

/**
 * When each fix of a replay is due, counted from [startMs] rather than from the
 * fix before it. Sleeping a whole step after each fix's own work ran the drive
 * clock about 15% ahead of the route at 5x (#1202), so the app's cooldowns
 * ended after too little of the drive.
 */
internal class ReplayPace(private val startMs: Long, private val intervalMs: Long, private val factor: Int) {

    /**
     * How long to sleep at [nowMs] before delivering fix number [index]. A late
     * replay catches up at no more than twice its pace: a burst would reach the
     * app as one fix, since the map reads only the newest per frame.
     */
    fun waitMs(index: Int, nowMs: Long): Long {
        val due = startMs + index * intervalMs / factor
        return (due - nowMs).coerceAtLeast((intervalMs / factor / 2).coerceAtLeast(1L))
    }
}

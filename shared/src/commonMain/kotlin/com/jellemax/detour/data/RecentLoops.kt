package com.jellemax.detour.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The last few spun loops, in memory only (#1137): [LoopSpin.spin] hands them
 * to the next spin so it prefers roads the rider has not just been offered.
 * Gone with the process.
 */
internal object RecentLoops {
    private const val KEEP = 3
    private val loops = ArrayDeque<List<LatLon>>()

    private val lock = Mutex()

    suspend fun snapshot(): List<List<LatLon>> = lock.withLock { loops.toList() }

    suspend fun remember(polyline: List<LatLon>) {
        if (polyline.size < 2) return
        lock.withLock {
            loops.addLast(polyline)
            while (loops.size > KEEP) loops.removeFirst()
        }
    }
}

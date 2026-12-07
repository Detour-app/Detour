package com.jellemax.detour.diag

import com.jellemax.detour.data.HeapLog
import com.jellemax.detour.data.TraceStore

/**
 * The Android half of [HeapLog] (#1065): reads the heap off [Runtime], which
 * `commonMain` cannot see. Three long reads and no allocation before
 * [HeapLog.record], so the crash handler can take a reading after an
 * OutOfMemoryError.
 */
internal object HeapSample {

    /** Counts a trace point toward the running trip's `pts`. */
    fun onTracePoint() = HeapLog.onTracePoint()

    /** Writes a HEAP line if a trip fix at [nowMs] is due one. Wall clock, not
     *  the drive clock: the crash handler has only the wall clock. */
    fun onTripFix(nowMs: Long = System.currentTimeMillis()) {
        if (HeapLog.sampleDue(nowMs)) record(nowMs)
    }

    fun record(nowMs: Long = System.currentTimeMillis()) {
        val rt = Runtime.getRuntime()
        record(nowMs, rt.totalMemory() - rt.freeMemory(), rt.maxMemory())
    }

    /** For a reading taken earlier, as the crash handler does before it
     *  allocates the stack trace. */
    fun record(nowMs: Long, usedBytes: Long, maxBytes: Long) {
        HeapLog.record(nowMs, usedBytes, maxBytes, TraceStore.cachedPointCount())
    }
}

package com.jellemax.detour.data

import kotlin.concurrent.Volatile

/**
 * Heap breadcrumbs for the [EventLog] (#1065), so an OutOfMemoryError's report
 * says how full the heap was, how long the trip had run and how much trace it
 * held, rather than only where the last allocation failed.
 *
 * One `HEAP` line reads `used=<MB>MB max=<MB>MB trip=<min>min pts=<n> hist=<n>`:
 * `pts` is trace points added since the trip began, `hist` the points in
 * [TraceStore]'s parsed history cache, `-` for either when there is none. A
 * line is written on a trip's first fix, then at most every [SAMPLE_EVERY_MS],
 * which together give a growth curve, and once more by the crash handler.
 * Counts and sizes only: no position, nothing about the account.
 *
 * The heap numbers come from the platform (`Runtime` on Android, in
 * `app/.../diag/HeapSample.kt`), which `commonMain` cannot read. One clock,
 * the wall clock, for the trip start and every sample alike.
 */
object HeapLog {

    /** Spacing of a trip's samples: a day-long trip adds 144 short lines, a
     *  few percent of [EventLog.MAX_BYTES]. */
    const val SAMPLE_EVERY_MS = 10 * 60_000L

    private const val NO_TRIP = -1L
    private const val BYTES_PER_MB = 1024L * 1024L
    private const val MS_PER_MIN = 60_000L

    // Written from the service's trip path and read from the crash handler.
    // pts is a single writer's counter; a sample racing a trip begin may read
    // the old trip's count, which a breadcrumb can live with.
    @Volatile private var tripStartMs = NO_TRIP
    @Volatile private var tripPoints = 0
    @Volatile private var nextSampleMs = 0L

    /** A trip began recording at [nowMs]: restart the count and sample on its
     *  first fix. */
    fun onTripBegin(nowMs: Long) {
        tripPoints = 0
        nextSampleMs = 0L
        tripStartMs = nowMs
    }

    fun onTripEnd() {
        tripStartMs = NO_TRIP
    }

    /** One trace point was added; counted only inside a trip. */
    fun onTracePoint() {
        if (tripStartMs != NO_TRIP) tripPoints++
    }

    /** True, once per [SAMPLE_EVERY_MS], when a trip fix at [nowMs] should
     *  write a sample. Never outside a trip. */
    fun sampleDue(nowMs: Long): Boolean {
        if (tripStartMs == NO_TRIP || nowMs < nextSampleMs) return false
        nextSampleMs = nowMs + SAMPLE_EVERY_MS
        return true
    }

    /** Records one `HEAP` line. Allocates only the line itself, so the crash
     *  handler can call it after an OutOfMemoryError. */
    fun record(nowMs: Long, usedBytes: Long, maxBytes: Long, storedPoints: Int?) {
        if (EventLog.sink == null) return
        EventLog.record(EventKind.HEAP, detail(nowMs, usedBytes, maxBytes, storedPoints))
    }

    internal fun detail(nowMs: Long, usedBytes: Long, maxBytes: Long, storedPoints: Int?): String {
        val start = tripStartMs
        val trip = if (start == NO_TRIP) "-" else "${(nowMs - start) / MS_PER_MIN}min"
        val pts = if (start == NO_TRIP) "-" else tripPoints.toString()
        return "used=${usedBytes / BYTES_PER_MB}MB max=${maxBytes / BYTES_PER_MB}MB " +
            "trip=$trip pts=$pts hist=${storedPoints ?: "-"}"
    }
}

package com.jellemax.detour.map

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.RouteResult

/**
 * The release build's half of `NavTrace`: no trace at all. The debug variant
 * compiles `app/src/debug/.../NavTrace.kt` instead, which records what
 * navigation showed and said for the test bench (#1202). Split by source set,
 * as `ReplayFixGate` is, so a shipped app has no way to log a rider's route.
 */
@Suppress("UNUSED_PARAMETER")
internal object NavTrace {
    val phone = NoNavTrace
    val car = NoNavTrace
}

/** The surface the shared code calls, doing nothing. */
@Suppress("UNUSED_PARAMETER")
internal object NoNavTrace {
    fun fix(
        route: RouteResult,
        destination: LatLon?,
        progress: NavEngine.Progress,
        offRouteShown: Boolean,
        fixElapsedMs: Long,
        nowMs: Long,
    ) = Unit
    fun prompt(text: String) = Unit
    fun spoken(text: String) = Unit
    fun rerouteRequested() = Unit
    fun rerouted(fresh: RouteResult?) = Unit
    fun arrived(at: LatLon) = Unit
    fun end() = Unit
}

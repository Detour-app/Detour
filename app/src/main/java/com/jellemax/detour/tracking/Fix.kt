package com.jellemax.detour.tracking

/** Latest location fix, published live for the map (fog, navigation) and the
 *  HUD. `speedMps` is the best available source — fresh OBD2, else board
 *  telemetry, else the phone's GPS — not necessarily GPS. Auto-start/stop and
 *  the fog trace deliberately stay on raw GPS; see onLocation. */
data class Fix(
    val lat: Double,
    val lon: Double,
    val speedMps: Double,
    val bearingDeg: Float?,
    val accuracyMeters: Float,
    /** Provider wall-clock UTC ([android.location.Location.getTime]). For anything that
     *  leaves this device: a peer reading a convoy or circle position has no way to
     *  interpret our uptime. */
    val timeMs: Long,
    /** Monotonic, on [android.os.SystemClock.elapsedRealtime]'s basis. For measuring this
     *  fix's *own age*, which is the only thing [timeMs] was ever wrong for: subtracting
     *  a provider wall clock from ours compares two clocks that only usually agree, so a
     *  device clock running persistently fast biases every answer in one direction. */
    val elapsedRealtimeMs: Long,
)

package com.jellemax.detour.tracking

import com.jellemax.detour.ble.BleNavServer
import com.jellemax.detour.ble.BoardTelemetry
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.obd2.Obd2Connection
import com.jellemax.detour.obd2.ObdTelemetry
import com.jellemax.detour.tracking.TripTrackingService.Companion.BOARD_TELEMETRY_STALE_MS
import com.jellemax.detour.tracking.TripTrackingService.Companion.OBD_TELEMETRY_STALE_MS

/**
 * The board's own GPS and IMU, treated as truth over the phone's
 * FusedLocationProvider/rotation-vector sensor when both are present:
 * a dash-mounted GPS antenna with clear sky and an IMU bolted to the
 * bike itself beat a phone in a pocket or a less rigid mount. Position
 * (lat/lon) stays the phone's alone — only speed and lean are compared
 * here, see the BLE server for the write side of this.
 *
 * `receivedAtMs` is stamped on arrival in [BleNavServer], not sent by the
 * board, so a stopped or disconnected board reads as stale within
 * [BOARD_TELEMETRY_STALE_MS] rather than freezing on its last number.
 */
internal fun freshBoardTelemetry(): BoardTelemetry? {
    val telemetry = BleNavServer.boardTelemetry.value ?: return null
    val age = System.currentTimeMillis() - telemetry.receivedAtMs
    return if (age in 0..BOARD_TELEMETRY_STALE_MS) telemetry else null
}

/** Mirrors [freshBoardTelemetry] exactly — see its own KDoc for why
 *  staleness is gated on arrival time rather than trusting the source to
 *  say when it disconnected. */
internal fun freshObdTelemetry(): ObdTelemetry? {
    val telemetry = Obd2Connection.telemetry.value ?: return null
    val age = System.currentTimeMillis() - telemetry.receivedAtMs
    return if (age in 0..OBD_TELEMETRY_STALE_MS) telemetry else null
}

/** OBD2 -> board telemetry -> phone GPS, highest priority first, each used
 *  only while fresh. Single definition of the priority chain that
 *  onTripLocation's effectiveSpeedMps and _lastFix both read. [obd] and
 *  [board] default to fresh snapshots; onTripLocation passes the ones it
 *  already took for that fix so its speed, attribution, engine-summary and
 *  speedIsReal reads all agree. */
internal fun resolveDisplaySpeedMps(
    gpsSpeedMps: Double,
    mode: TravelMode,
    obd: ObdTelemetry? = freshObdTelemetry(),
    board: BoardTelemetry? = freshBoardTelemetry(),
): Double =
    obdSpeedMpsFrom(obd, gpsSpeedMps, mode)
        ?: board
            ?.takeIf { it.hasSpeed }
            ?.let { it.speedKmh / 3.6 }
        ?: gpsSpeedMps

/** Everything the rest of the per-fix pipeline needs to know about this
 *  fix's speed, decided once from one telemetry snapshot so no two readers
 *  can disagree about it. */
internal data class FixSpeed(
    val obd: ObdTelemetry?,
    val effectiveMps: Double,
    val isReal: Boolean,
    val recordedFixMs: Long,
)

/** Fresh OBD2 vehicle speed in m/s from an already-taken [telemetry] snapshot,
 *  or null when there is none to trust. Pulled out of the service so one fix
 *  takes a single [com.jellemax.detour.obd2.Obd2Connection.telemetry] snapshot
 *  and feeds it to both the display-speed chain and the attribution counter,
 *  rather than each re-sampling and possibly disagreeing.
 *
 *  `mode.tracksGForce` is currently always true (only CAR and MOTO exist) and
 *  is kept for a future non-g-force mode. The real safeguard is
 *  [TripTrackingService.OBD_ZERO_OVERRIDE_MPS]: a hot dongle in a parked car
 *  reports ~0 km/h, so a near-zero reading is dropped when the phone's own GPS
 *  is sure the vehicle is moving. */
internal fun obdSpeedMpsFrom(
    telemetry: ObdTelemetry?,
    gpsSpeedMps: Double,
    mode: TravelMode,
): Double? = telemetry
    ?.takeIf { mode.tracksGForce && it.hasSpeed }
    ?.takeUnless { it.speedKmh < 1.0 && gpsSpeedMps > TripTrackingService.OBD_ZERO_OVERRIDE_MPS }
    ?.let { it.speedKmh / 3.6 }

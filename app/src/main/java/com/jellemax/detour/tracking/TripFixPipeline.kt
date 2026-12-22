package com.jellemax.detour.tracking

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.drive.HardEventDetector
import com.jellemax.detour.drive.RoadTypeTracker
import com.jellemax.detour.drive.SpeedLimitTracker
import com.jellemax.detour.drive.TripFixMath
import com.jellemax.detour.obd2.ObdTelemetry
import com.jellemax.detour.tracking.TripTrackingService.Companion.WIDE_OPEN_THROTTLE_PCT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The per-fix trip pipeline: the steps [TripTrackingService]'s
 * `onTripLocation` runs on every location fix of a recording trip, folding it
 * into [session]'s accumulators. Stateless on purpose — every value it reads or
 * writes lives on [TripSession]; `onTripLocation` itself, which ends trips and
 * publishes the service's stats, stays on the service.
 *
 * Bucket 2 by §8.7 (per-fix state machine), so its home would be
 * `shared/…/drive/`. Blocker: it reads [ObdTelemetry], `BoardTelemetry` and
 * [LocationFix], which are all `app/` types — moving it needs those in
 * commonMain first. The blocker is named here per §8.9.
 */
internal class TripFixPipeline(
    private val session: TripSession,
    private val clock: DriveClock,
    private val serviceScope: CoroutineScope,
) {
    fun resolveSpeed(location: LocationFix, speed: Double, stats: TripStats): FixSpeed {
        // One OBD2 snapshot for this fix: the speed chain, the attribution
        // counter, the engine-summary fold and speedIsReal all read the same
        // values, so a poll landing mid-function can't make them disagree.
        val obd = freshObdTelemetry()
        // Same rule for the board's BLE telemetry, and for the same reason: the
        // speed chain and speedIsReal below both consult it, and a packet
        // landing between two reads would let speedIsReal vouch for a number
        // effectiveSpeedMps never saw (or drop a fix it did).
        val board = freshBoardTelemetry()

        // Best-available speed for the recorded-trip pipeline (hard-event / stop
        // detectors, SpeedLimitTracker, RoadTypeTracker, persisted topSpeedMps).
        // See resolveDisplaySpeedMps for the OBD2/board/GPS priority. `speed`
        // still drives auto-start/stop and the fog trace, which stay on the
        // phone's own GPS pipeline regardless of what's paired.
        val effectiveSpeedMps = resolveDisplaySpeedMps(speed, stats.mode, obd, board)

        // Which source actually drove that number, for the per-trip
        // obd2SpeedPct. Same decision resolveDisplaySpeedMps uses for its OBD2
        // arm — board telemetry winning does not count, GPS fallback does not
        // count.
        // Non-null iff effectiveSpeedMps is the OBD adapter's reading
        // (not board telemetry, not the GPS fallback). Drives both the per-trip
        // attribution counter and the recorded-trip fix clock (#98).
        val obdSpeedMps = obdSpeedMpsFrom(obd, speed, stats.mode)
        session.speedFixesTotal++
        if (obdSpeedMps != null) {
            session.obd2SpeedFixes++
        }

        return FixSpeed(
            obd = obd,
            effectiveMps = effectiveSpeedMps,
            // speedOf() hands back a fabricated 0.0 sentinel for a coarse/no-speed
            // fix (see its own doc) — not a real zero-speed measurement. Feeding
            // that into the physics-based detectors as if it were real reads a
            // tunnel/parking-garage GPS gap as "suddenly stopped": a false hard
            // brake, and potentially a false stop. Real iff this fix's own
            // hasSpeed() is set, or fresh OBD2/board telemetry supplied the number
            // effectiveSpeedMps is using.
            isReal = TripFixMath.speedIsReal(
                fixHasSpeed = location.speedMps != null,
                boardHasSpeed = board != null && board.hasSpeed,
                modeTracksGForce = stats.mode.tracksGForce,
                obdHasSpeed = obd != null && obd.hasSpeed,
            ),
            // The hard-brake/accel and stop detectors derive Δt from this. An
            // OBD-driven speed keeps the adapter's own arrival clock so PID 0D's
            // ~1 Hz jitter lands in the Δt (#98); a GPS speed takes the drive
            // clock's fix time, so a compressed replay's Δt is drive time (#473).
            recordedFixMs = TripFixMath.recordedFixMs(
                obdDroveSpeed = obdSpeedMps != null,
                obdReceivedAtMs = obd?.receivedAtMs,
                locationTimeMs = clock.fixTimeMs(location.timeMs),
            ),
        )
    }

    /**
     * Folds this fix's OBD2 telemetry into the accumulators endTrip turns into
     * DrivingStats.maxRpm/avgRpm/throttle. Sampled here on the same snapshot
     * and the same mode/freshness gate as the speed arm — it was a free-running
     * Obd2Connection.telemetry collector, which raced endTrip's non-suspending
     * read of these vars and recorded emissions the speed path would have
     * rejected. onTripLocation only runs mid-trip, so this is trip-scoped by
     * construction.
     *
     * [hopMeters] is the distance this fix banked, for the L/100km denominator.
     */
    fun foldEngineSummary(obd: ObdTelemetry?, stats: TripStats, hopMeters: Double) {
        if (!stats.mode.tracksGForce || obd == null) return
        if (obd.hasRpm) {
            session.obdMaxRpm = maxOf(session.obdMaxRpm, obd.rpmValue)
            session.obdRpmSum += obd.rpmValue
            session.obdRpmSamples++
        }
        if (obd.hasThrottle) {
            session.obdMaxThrottlePct = maxOf(session.obdMaxThrottlePct, obd.throttlePct)
            session.obdThrottleSamples++
            if (obd.throttlePct > WIDE_OPEN_THROTTLE_PCT) session.obdWideOpenThrottleSamples++
        }
        if (!obd.hasFuelRate) return
        // Fuel is a rate, so it's integrated over time, not averaged like
        // RPM above: this fix's L/h held over the gap since the last fuel
        // sample, dropped (not saturated) when that gap is outside 1..15s.
        // The gap is measured on the OBD reading's own arrival clock
        // (receivedAtMs), not the GPS fix clock: fuelRateLph was valid at
        // that instant, and the ~1 Hz OBD poll cadence is not the GPS
        // fix cadence. It also keeps integrating correctly through a
        // short GPS-staleness window (a redelivered stale fix freezes
        // location.time) as long as the adapter is alive and the gap is
        // inside the 15s cap (#98).
        val fixMs = obd.receivedAtMs
        cappedFixDtSec(fixMs, session.lastFuelSampleMs)?.let { dtSec ->
            session.fuelMlAccum += obd.fuelRateLph * (1000.0 / 3600.0) * dtSec
            // Distance covered while a fuel reading was live — the L/100km
            // denominator, so a mid-trip disconnect can't make a partial
            // measurement look like a whole-trip figure.
            session.fuelSampledMeters += hopMeters.coerceAtLeast(0.0)
        }
        session.lastFuelSampleMs = fixMs
        if (obd.fuelEstimated) session.fuelWasEstimated = true
    }

    fun detectHardEvents(location: LocationFix, stats: TripStats, fix: FixSpeed) {
        // Thresholds here are scoped to car/moto (tracksGForce) — a bike or walk
        // decelerating normally must not print a "hard brake" meant for a vehicle.
        // Cornering is separately gated: heading-rate below to CAR, lean-based
        // cornering (recordLean) to tracksLean.
        if (stats.mode.tracksGForce) {
            if (fix.isReal) {
                val speedResult =
                    HardEventDetector.onSpeedFix(session.speedEventState, fix.effectiveMps, fix.recordedFixMs)
                // Counts the event and pins it where this fix was.
                session.onSpeedFix(speedResult, fix.recordedFixMs)
            }
            // No speedIsReal guard needed: a fabricated 0.0 here just fails the
            // MIN_CORNER_SPEED_MPS gate harmlessly inside onHeadingFix.
            if (stats.mode == TravelMode.CAR && location.bearingDeg != null) {
                val (nextHeadingState, cornerEvent) = HardEventDetector.onHeadingFix(
                    session.headingEventState, location.bearingDeg.toDouble(), fix.effectiveMps,
                    clock.fixTimeMs(location.timeMs))
                session.onHeadingFix(nextHeadingState, cornerEvent)
            }
        }
        // Stops/speeding are meaningful for every mode, so no tracksGForce gate
        // here — but a fabricated zero must not open or resolve a stop candidate,
        // so this still needs the speedIsReal guard. Skipping entirely (rather
        // than feeding the sentinel) lets the state's stale lastFixMs carry
        // forward, so the next real fix's own Δt naturally spans the gap.
        if (fix.isReal) {
            session.onStopFix(fix.effectiveMps, fix.recordedFixMs)
        }
    }

    /** Advances the trip's speed-limit state for this fix (fetching ways when
     *  the tracker asks for them) and folds any time spent over the limit into
     *  `secondsOverLimit`. Null when the fix carried no real speed measurement. */
    fun updateSpeedLimit(location: LocationFix, fix: FixSpeed, now: Long): Boolean? {
        val here = LatLon(location.lat, location.lon)
        val bearing = location.bearingDeg?.toDouble()
        if (fix.effectiveMps >= SpeedLimitTracker.MIN_MPS &&
            SpeedLimitTracker.needsWays(session.tripLimitState, here, now) &&
            session.tripLimitFetchJob?.isActive != true
        ) {
            session.tripLimitState = SpeedLimitTracker.fetchStarted(session.tripLimitState, now)
            // Fetch on IO, write back on Main: onFix runs on the location
            // thread (main looper), so both read-modify-writes of tripLimitState
            // stay on one thread and neither drops the other's update (#1238).
            session.tripLimitFetchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                val ways = runCatching { withContext(Dispatchers.IO) { RoadRoulette.speedLimitWays(here) } }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                session.tripLimitState = SpeedLimitTracker.withWays(session.tripLimitState, ways, here)
            }
        }
        session.tripLimitState = SpeedLimitTracker.onFix(session.tripLimitState, here, bearing, fix.effectiveMps)
        val limitKmh = session.tripLimitState.limitKmh
        // Same speedIsReal guard as the detectors, and the same reason: a
        // fabricated zero must not read as "suddenly under the limit" nor have
        // its (bogus) duration folded into secondsOverLimit. lastLimitFixMs is
        // left stale on a skipped fix so the next real fix's Δt spans the gap.
        if (!fix.isReal) return null
        val over = SpeedLimitTracker.isOverLimit(fix.effectiveMps * 3.6, limitKmh)
        val fixMs = clock.fixTimeMs(location.timeMs)
        if (over) cappedFixDtSec(fixMs, session.lastLimitFixMs)?.let { session.secondsOverLimit += it }
        session.lastLimitFixMs = fixMs
        return over
    }

    /**
     * Attributes this fix's banked distance to a road class, fetching ways when
     * the tracker asks for them.
     *
     * [hopMeters] reuses the hop the distance accumulator already computed under
     * both its guards (accuracy AND recency) rather than tracking a third
     * `lastFixLocation` anchor with only the accuracy half of that gate — an
     * accuracy-only guard would let a post-tunnel/post-parking-garage GPS
     * re-acquire, fully accurate but far from the last real fix, attribute
     * several kilometres to whatever class the reacquire fix snaps to. It is
     * zero when the accumulator's guard did not pass. No speedIsReal guard
     * needed here — this is driven by the accuracy+recency-gated distance hop,
     * not raw speed.
     */
    fun updateRoadType(
        location: LocationFix,
        stats: TripStats,
        fix: FixSpeed,
        hopMeters: Double,
        now: Long,
    ) {
        // Scoped to car/moto (tracksGForce), same reasoning as the hard-event
        // block: a walk/bike's road-type mix isn't part of this stat.
        if (!stats.mode.tracksGForce) return
        val here = LatLon(location.lat, location.lon)
        if (fix.effectiveMps >= SpeedLimitTracker.MIN_MPS &&
            RoadTypeTracker.needsWays(session.roadTypeState, here, now) &&
            session.roadTypeFetchJob?.isActive != true
        ) {
            session.roadTypeState = RoadTypeTracker.fetchStarted(session.roadTypeState, now)
            // Fetch on IO, write back on Main — same reason as updateSpeedLimit (#1238).
            // Rethrow cancellation rather than let runCatching swallow it (same pattern
            // Task 4 established for SpeedLimitTracker's fetch) — RoadTypeTracker.fetchWays
            // is nullable with the identical null-vs-empty contract, so getOrNull, not
            // getOrDefault(emptyList()): collapsing a cancelled/failed fetch to emptyList()
            // would make withWays treat it as "confirmed no roads here."
            session.roadTypeFetchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                val ways = runCatching { withContext(Dispatchers.IO) { RoadTypeTracker.fetchWays(here) } }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                session.roadTypeState = RoadTypeTracker.withWays(session.roadTypeState, ways, here)
            }
        }
        if (hopMeters > 0.0) {
            val bearing = location.bearingDeg?.toDouble()
            session.roadTypeState = RoadTypeTracker.onFix(session.roadTypeState, here, bearing, hopMeters)
        }
    }
}

/** Seconds between [lastMs] and [nowMs], or null when [lastMs] is unset (0) or
 *  the gap is outside [TripFixMath.MIN_FIX_GAP_MS]..[TripFixMath.MAX_FIX_GAP_MS]
 *  — a tunnel, a Doze window, a BT dropout.
 *  Dropping the Δt (rather than clamping it) means the *next* real fix's own
 *  gap spans the lost interval, instead of this fix inventing a saturated 15 s
 *  of fuel burn or over-limit time. Shared by the fuel integrator and
 *  secondsOverLimit; the trace-distance gate keeps its own GPS-clock check.
 *
 *  Same window as the distance accumulator's, but not the same clock: that gate
 *  always measures GPS fix times, while this one measures whichever clock the
 *  caller passes — the OBD reading's arrival time for the fuel accumulators,
 *  location.time for secondsOverLimit. Kept separate for exactly that reason —
 *  do not fold one into the other. */
internal fun cappedFixDtSec(nowMs: Long, lastMs: Long): Double? =
    (nowMs - lastMs)
        .takeIf {
            lastMs > 0L &&
                it in TripFixMath.MIN_FIX_GAP_MS..TripFixMath.MAX_FIX_GAP_MS
        }
        ?.let { it / 1000.0 }

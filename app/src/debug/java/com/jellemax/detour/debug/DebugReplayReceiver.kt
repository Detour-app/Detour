package com.jellemax.detour.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.tracking.DriveClocks
import com.jellemax.detour.tracking.LocationSources
import com.jellemax.detour.tracking.ReplayFixGate
import com.jellemax.detour.tracking.ReplayMode
import com.jellemax.detour.ui.SpinResult
import com.jellemax.detour.ui.SpinResultHolder
import java.io.File

/**
 * The rig's way into the app: how fast a replay is running, and whether the app
 * should believe anything but the replay.
 *
 * Debug source set only. Neither this class nor the manifest entry registering it
 * exists in a release build, so there is no route to [ReplayMode] or to the
 * drive clock's `setScale` in a shipped app. That is now structural on both
 * sides: [DriveClocks]'s release twin holds a [com.jellemax.detour.tracking.SystemDriveClock]
 * and declares no `setScale` at all, so a shipped app has no compressed clock to
 * decline at runtime — it has no route to one (#307).
 *
 * Out of band, and it has to be: the factor was first stamped onto every mocked
 * `Location` in `MockService`, and Play Services' fused provider delivered every
 * one of those fixes with `extras=null`. Only the standard `Location` fields cross
 * that boundary — which is also why the gate reads `isMock` rather than something
 * the harness attached.
 *
 * `start-replay.sh` sends both extras on the way in and `stop-replay.sh` sends
 * their defaults on the way out, so a replay cannot leave the app scaled or deaf
 * to the world. By hand:
 *
 * ```
 * # enter mock-only mode at 5x
 * adb shell am broadcast -n io.github.maxke24.detour.debug/com.jellemax.detour.debug.DebugReplayReceiver \
 *     --ez mock_only true --ei speedup 5
 *
 * # back to normal
 * adb shell am broadcast -n io.github.maxke24.detour.debug/com.jellemax.detour.debug.DebugReplayReceiver \
 *     --ez mock_only false --ei speedup 1
 * ```
 *
 * The two extras are independent: sending only `speedup` re-paces a run without
 * touching the mode, which is what `replay-speed.sh` does mid-replay.
 */
class DebugReplayReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra(EXTRA_NAV_TO)?.let { seedDestination(it) }
        if (intent.hasExtra(EXTRA_MOCK_ONLY)) {
            if (intent.getBooleanExtra(EXTRA_MOCK_ONLY, false)) {
                // Reset on the way in rather than on the way out: the count
                // belongs to the run that is starting, and a run that ended
                // badly should leave its number readable afterwards.
                ReplayFixGate.reset()
                ReplayMode.enter()
            } else {
                ReplayMode.exit()
                report(context)
            }
        }
        // The port rig (#306): fixes come from a route in this app's own files
        // instead of through the platform. Handled before the speed factor,
        // because arming sets the factor itself — the pacing and the drive clock
        // are two halves of one decision and must not be set separately.
        if (intent.hasExtra(EXTRA_PORT_ROUTE)) {
            val route = intent.getStringExtra(EXTRA_PORT_ROUTE).orEmpty()
            val source = LocationSources.replay
            when {
                source == null ->
                    Log.w(TAG, "no location source yet — start the app before arming the port")
                route.isEmpty() -> {
                    source.disarm()
                    Log.i(TAG, "port replay disarmed; fixes come from the platform again")
                }
                else -> source.arm(
                    routeFile = route,
                    intervalMs = intent.getLongExtra(EXTRA_INTERVAL_MS, 1_000L),
                    speedup = intent.getIntExtra(EXTRA_SPEEDUP, 1),
                )
            }
            // What `am broadcast` prints, so a script can retry until the
            // tracking service is up instead of guessing at a delay.
            if (isOrderedBroadcast) resultData = if (source?.armed == true) "armed" else "not armed"
            return
        }
        if (intent.hasExtra(EXTRA_SPEEDUP)) {
            val speedup = intent.getIntExtra(EXTRA_SPEEDUP, 1)
            DriveClocks.current.setScale(speedup)
            Log.i(TAG, "asked for ${speedup}x, clock is now ${DriveClocks.current.scale()}x")
        }
    }

    /**
     * Picks [latLon] ("lat,lon") as the destination, as a tap on the map would,
     * for the next MapScreen to open with (#1202). The route's last point is
     * hard to hit by hand, and arrival depends on it. The rider still presses
     * Start, so guidance begins the way it does on a ride.
     */
    private fun seedDestination(latLon: String) {
        val (lat, lon) = latLon.split(',').mapNotNull { it.trim().toDoubleOrNull() }.takeIf { it.size == 2 }
            ?: return Unit.also { Log.w(TAG, "$EXTRA_NAV_TO needs lat,lon") }
        SpinResultHolder.publish(SpinResult(destination = LatLon(lat, lon), destinationName = "Replay end"))
        Log.i(TAG, "destination set; open the map and press Start")
    }

    /**
     * Writes the run's counters where a script can read them.
     *
     * A file rather than a log line, and that is not a preference: logcat over
     * Wi-Fi adb dropped this line on three runs out of three while the same
     * broadcast plainly worked, which makes a ramp look like it measured
     * nothing. `files/replay-run.txt` is read back with
     * `run-as io.github.maxke24.detour.debug cat files/replay-run.txt` and
     * survives until the next run overwrites it.
     */
    private fun report(context: Context) {
        val line = "delivered=${ReplayFixGate.accepted} rejected=${ReplayFixGate.rejected}"
        runCatching { File(context.filesDir, RUN_FILE).writeText(line + "\n") }
            .onFailure { Log.w(TAG, "could not write $RUN_FILE", it) }
        Log.i(TAG, "run $line")
    }

    private companion object {
        const val RUN_FILE = "replay-run.txt"
        const val EXTRA_MOCK_ONLY = "mock_only"
        /** A route file in *this* app's filesDir; empty string disarms. */
        const val EXTRA_PORT_ROUTE = "port_route"
        /** "lat,lon": the destination the map opens with. */
        const val EXTRA_NAV_TO = "nav_to"
        const val EXTRA_INTERVAL_MS = "interval_ms"
        const val EXTRA_SPEEDUP = "speedup"
        const val TAG = "DebugReplay"
    }
}

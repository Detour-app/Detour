package com.jellemax.detour.map

import android.util.Log
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NavEngine
import com.jellemax.detour.data.NavInstruction
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.tracking.DriveClocks
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.util.concurrent.Executors

/**
 * What navigation showed and said, one line per event (#1202, T5 of
 * docs/NAVIGATION_TEST_BENCH.md), in the format of the drive simulator's
 * `SimRun.transcript()`: `t=<s>\t<event>\t…`. `tools/nav-bench/replay_trace.py`
 * compares the two.
 *
 * Debug build only, by source set: the release twin does nothing.
 *
 * Each surface has its own recorder, since both can navigate at once. A line
 * goes to logcat, and to `files/nav-trace-<surface>.txt`, which the script
 * reads: logcat over Wi-Fi adb drops lines, and caps their length well below
 * a route's. The file holds the last session only.
 *
 * Main thread only, like everything that calls it.
 */
internal object NavTrace {
    private const val TAG = "DetourNavTrace"

    private val time = NavTraceTime { DriveClocks.current.nowMs() }
    private val writer = Executors.newSingleThreadExecutor()

    @Volatile
    private var dir: File? = null

    val phone = NavTraceRecorder(time) { write("phone", it) }
    val car = NavTraceRecorder(time) { write("car", it) }

    /** Where the trace files go, set once the tracking service exists. */
    fun writeTo(filesDir: File) {
        dir = filesDir
    }

    /** The replay is about to deliver its fix number [index]. */
    fun replayFix(index: Int, intervalMs: Long) {
        time.replayFix(index, intervalMs)
        if (index == 0) both { it.mark("replay") }
    }

    /** The replay delivered its last fix, or was stopped. */
    fun replayEnded() {
        both { it.mark("replay_end") }
        time.replayEnded()
    }

    private inline fun both(action: (NavTraceRecorder) -> Unit) {
        action(phone)
        action(car)
    }

    private fun write(surface: String, line: NavTraceLine) {
        line.summary?.let { Log.i(TAG, "$it\tsrc=$surface") }
        val file = File(dir ?: return, "nav-trace-$surface.txt")
        writer.execute {
            runCatching { if (line.first) file.writeText(line.full + "\n") else file.appendText(line.full + "\n") }
                .onFailure { Log.w(TAG, "could not write ${file.name}", it) }
        }
    }
}

/** A trace line: [full] for the file, [summary] for logcat (null: not there), [first] of its session. */
internal class NavTraceLine(val full: String, val summary: String? = full, val first: Boolean = false)

/**
 * The drive time of a trace. While a replay runs, it is the replayed fix's
 * place in the route plus the drive clock since that fix, so a pacing loop
 * that runs a few ms slow per fix does not drift away from the route over an
 * hour. Null with no replay; the recorder then counts from its first fix.
 */
internal class NavTraceTime(private val clockMs: () -> Long) {
    private var fixAtMs = 0L
    private var fixClockMs: Long? = null

    /** The replayed fix the app has now; null with no replay. */
    var fixIndex: Int? = null
        private set

    fun nowMs(): Long = clockMs()

    fun replayFix(index: Int, intervalMs: Long) {
        fixAtMs = index * intervalMs
        fixClockMs = clockMs()
        fixIndex = index
    }

    fun replayEnded() {
        fixClockMs = null
        fixIndex = null
    }

    fun replayMs(): Long? = fixClockMs?.let { fixAtMs + clockMs() - it }
}

/** One surface's trace. [fix] opens a session, [end] closes it. */
internal class NavTraceRecorder(private val time: NavTraceTime, private val sink: (NavTraceLine) -> Unit) {

    private class Session(val startMs: Long, val destination: LatLon?) {
        var route: RouteResult? = null
        var banner: NavInstruction? = null
        var offRoute = false
        var alongMeters = 0
        var fixIndex: Int? = null
        /** The fix last read, by its own stamp. */
        var fixElapsedMs: Long? = null
        /** Handed to the voice and not yet heard back from. One slot, as the
         *  voice has: a newer prompt replaces the older. */
        var prompt: String? = null
    }

    private var session: Session? = null

    /** What the surface shows for the fix stamped [fixElapsedMs]: [progress] on
     *  [route], and whether its "Off route" is up. [nowMs] is the drive clock
     *  the surface decided on. */
    fun fix(
        route: RouteResult,
        destination: LatLon?,
        progress: NavEngine.Progress,
        offRouteShown: Boolean,
        fixElapsedMs: Long,
        nowMs: Long,
    ) {
        val s = session ?: Session(time.nowMs(), destination).also {
            session = it
            val dest = destination?.let { d -> "\tdest=${d.lat},${d.lon}" }.orEmpty()
            sink(NavTraceLine("t=${seconds(it)}\tstart$dest", "t=${seconds(it)}\tstart", first = true))
        }
        s.alongMeters = (progress.routeMeters - progress.remainingMeters).toInt()
        if (route !== s.route) {
            s.route = route
            sink(NavTraceLine(
                "t=${seconds(s)}\troute\t${routeJson(route)}",
                "t=${seconds(s)}\troute\tpoints=${route.polyline.size}\tinstructions=${route.instructions.size}",
            ))
        }
        fixClock(s, fixElapsedMs, nowMs)
        if (offRouteShown != s.offRoute) {
            s.offRoute = offRouteShown
            line(s, (if (offRouteShown) "off_route" else "on_route") + "\tat=${s.alongMeters}m")
        }
        progress.nextInstruction?.takeIf { it != s.banner }?.let {
            s.banner = it
            val exit = if (it.exitNumber != 0) " exit=${it.exitNumber}" else ""
            line(s, "banner\tsign=${it.sign}$exit\t\"${it.text}\"" +
                "\tin=${progress.distanceToTurnMeters.toInt()}m\tat=${s.alongMeters}m")
        }
    }

    /** The drive clock at each replayed fix, once: the rules time their dwells
     *  and cooldowns on it, and it is never exactly the route's own time. The
     *  simulator reads it back, so both decide on the same readings: the
     *  surface's own, as one taken here is a few ms later, enough to land on
     *  the other side of a cooldown. Nothing
     *  for a fix read again: the replay can be one ahead of what the surface
     *  has, and a line then would say the new route was read on the next fix. */
    private fun fixClock(s: Session, fixElapsedMs: Long, nowMs: Long) {
        if (fixElapsedMs == s.fixElapsedMs) return
        s.fixElapsedMs = fixElapsedMs
        val index = time.fixIndex?.takeIf { it != s.fixIndex } ?: return
        s.fixIndex = index
        sink(NavTraceLine("t=${seconds(s)}\tfix\t$index\t$nowMs", summary = null))
    }

    /** A turn prompt is due. Written by [spoken], once the voice takes it, so
     *  a prompt that is muted or refused audio focus is missing from the trace. */
    fun prompt(text: String) {
        session?.prompt = text
    }

    /** This surface's voice said [text]; ignored unless it is this session's [prompt]
     *  (camera and convoy alerts use the same voice). */
    fun spoken(text: String) {
        val s = session ?: return
        if (s.prompt != text) return
        s.prompt = null
        line(s, "speak\t\"$text\"")
    }

    fun rerouteRequested() = mark("reroute_request")

    /** The request's answer: the [fresh] route, or null when it failed. Written
     *  whole, as the `route` line only follows if the surface comes to show it;
     *  `same` when it equals the route the surface last showed. */
    fun rerouted(fresh: RouteResult?) {
        val s = session ?: return
        val summary = "t=${seconds(s)}\treroute\tat=${s.alongMeters}m\tok=${fresh != null}"
        val answer = fresh?.let { if (it == s.route) "\tsame" else "\t${routeJson(it)}" }.orEmpty()
        sink(NavTraceLine(summary + answer, summary))
    }

    fun arrived(at: LatLon) {
        val s = session ?: return
        val left = s.destination?.let { "\tfrom_dest=${RoadRoulette.distanceMeters(at, it).toInt()}m" }.orEmpty()
        line(s, "arrive$left")
    }

    /** Guidance is off, by arrival or by the rider. Safe to repeat. */
    fun end() {
        mark("end")
        session = null
    }

    /** A line of only [event]; nothing outside a session. */
    fun mark(event: String) {
        session?.let { line(it, event) }
    }

    private fun line(s: Session, text: String) = sink(NavTraceLine("t=${seconds(s)}\t$text"))

    private fun seconds(s: Session): Long = (time.replayMs() ?: (time.nowMs() - s.startMs)) / MS_PER_S

    /** The parts of [route] the navigation rules read, for the simulator to
     *  ride the same line (`DeviceTrace.kt` in the drivesim tests). */
    private fun routeJson(route: RouteResult): String = buildJsonObject {
        putJsonArray("points") {
            route.polyline.forEach { p -> addJsonArray { add(p.lat); add(p.lon) } }
        }
        putJsonArray("instructions") {
            route.instructions.forEach { ins ->
                addJsonObject {
                    put("text", ins.text)
                    put("distance", ins.distanceMeters)
                    put("sign", ins.sign)
                    put("start", ins.startIndex)
                    put("end", ins.endIndex)
                    put("exit", ins.exitNumber)
                }
            }
        }
    }.toString()

    private companion object {
        const val MS_PER_S = 1_000L
    }
}

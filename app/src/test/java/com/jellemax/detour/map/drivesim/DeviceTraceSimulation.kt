package com.jellemax.detour.map.drivesim

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Not a check but an entry point, for `tools/nav-bench/replay_trace.py`
 * (#1202): given a directory holding a device's `device.txt` and the replayed
 * `fixes.txt`, writes the transcript the simulator produces for them to
 * `simulated.txt`. Skipped in an ordinary test run.
 */
class DeviceTraceSimulation {

    @Test
    fun writeTheSimulatedTranscript() {
        val path = System.getProperty(DIR_PROPERTY).orEmpty()
        assumeTrue("DETOUR_NAV_TRACE is not set", path.isNotEmpty())
        val dir = File(path)
        val fixes = DeviceTrace.readFixes(File(dir, "fixes.txt").readText())
        val run = DeviceTrace.parse(File(dir, "device.txt").readText()).simulate(fixes)
        File(dir, "simulated.txt").writeText(run.transcript() + "\n")
    }

    private companion object {
        const val DIR_PROPERTY = "detour.navTraceDir"
    }
}

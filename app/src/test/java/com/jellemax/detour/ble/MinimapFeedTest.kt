package com.jellemax.detour.ble

import com.jellemax.detour.data.HighwayClass
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.drive.MinimapKind
import com.jellemax.detour.drive.RoadTypeTracker
import com.jellemax.detour.tracking.Fix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MinimapFeedTest {

    private var wanted = true
    private var ways: List<RoadTypeTracker.ClassifiedWay>? =
        listOf(RoadTypeTracker.ClassifiedWay(HighwayClass.LOCAL, northFrom(HERE)))
    private val fetches = mutableListOf<LatLon>()
    private val frames = mutableListOf<ByteArray>()
    private var forgotten = 0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val link = MinimapFeed.Link(
        wanted = { wanted },
        fetchWays = { fetches += it; ways },
        send = { frames += it },
        forget = { forgotten++ },
        main = Dispatchers.Unconfined,
    )

    @After fun resetFeed() {
        MinimapFeed.route = null
        wanted = false
        fix()
    }

    /** One fix, waited out, so the next one sees its roads. */
    private fun fix(at: LatLon = HERE, elapsedMs: Long = 1_000_000L) {
        MinimapFeed.onFix(
            Fix(
                lat = at.lat, lon = at.lon, speedMps = 14.0, bearingDeg = 0f, accuracyMeters = 5f,
                timeMs = elapsedMs, elapsedRealtimeMs = elapsedMs,
            ),
            scope, link,
        )
        runBlocking { scope.coroutineContext.job.children.toList().forEach { job: Job -> job.join() } }
    }

    @Test fun `display off or no subscriber fetches nothing and sends nothing`() {
        wanted = false
        MinimapFeed.route = northFrom(HERE)
        fix()
        assertEquals(0, fetches.size)
        assertEquals(0, frames.size)
        assertEquals(0, forgotten)
    }

    @Test fun `a subscriber gets the roads with the route last`() {
        MinimapFeed.route = northFrom(HERE)
        fix()
        fix(elapsedMs = 1_001_000L)
        assertEquals(2, frames.size)
        assertEquals(listOf(MinimapKind.MINOR.code, MinimapKind.ROUTE.code), kinds(frames.last()))
    }

    @Test fun `without a route only roads are drawn`() {
        fix()
        fix(elapsedMs = 1_001_000L)
        assertEquals(listOf(MinimapKind.MINOR.code), kinds(frames.last()))
    }

    @Test fun `roads are fetched again only after leaving the area`() {
        fix()
        fix(elapsedMs = 1_100_000L)
        assertEquals(1, fetches.size)
        val further = LatLon(HERE.lat + 0.01, HERE.lon) // 1.1 km
        fix(further, elapsedMs = 1_200_000L)
        assertEquals(listOf(HERE, further), fetches)
    }

    @Test fun `a failed fetch still sends the route`() {
        ways = null
        MinimapFeed.route = northFrom(HERE)
        fix()
        fix(elapsedMs = 1_001_000L)
        assertEquals(listOf(MinimapKind.ROUTE.code), kinds(frames.last()))
    }

    @Test fun `the last subscriber leaving clears the roads and the replayed frame once`() {
        fix()
        wanted = false
        fix(elapsedMs = 1_001_000L)
        fix(elapsedMs = 1_002_000L)
        assertEquals(1, forgotten)

        // Back in the same place: fetched afresh, and nothing drawn from before.
        wanted = true
        ways = null
        fix(elapsedMs = 1_003_000L)
        fix(elapsedMs = 1_004_000L)
        assertTrue(fetches.size >= 2)
        assertEquals(emptyList<Int>(), kinds(frames.last()))
    }

    /** The record kinds in wire order; see [com.jellemax.detour.drive.Minimap] for the layout. */
    private fun kinds(frame: ByteArray): List<Int> {
        val kinds = mutableListOf<Int>()
        var i = 2
        while (i < frame.size) {
            kinds += frame[i].toInt()
            i += 2 + 4 * (frame[i + 1].toInt() and 0xFF)
        }
        return kinds
    }

    private companion object {
        val HERE = LatLon(51.0, 4.0)

        fun northFrom(p: LatLon) = listOf(p, LatLon(p.lat + 0.001, p.lon), LatLon(p.lat + 0.002, p.lon))
    }
}

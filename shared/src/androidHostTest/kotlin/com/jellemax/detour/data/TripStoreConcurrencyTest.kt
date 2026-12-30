package com.jellemax.detour.data

import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonArray
import okio.Path
import okio.Path.Companion.toPath

/**
 * [TripStore]'s read-modify-writes over real files: two at once must both land
 * (#1303), and a sync's write-back must keep a score the server has not seen.
 * Android-only for the reason [TripStoreDeleteTest] gives.
 */
class TripStoreConcurrencyTest {

    private lateinit var root: Path

    @BeforeTest
    fun startInAnEmptyFilesDir() {
        root = Files.createTempDirectory("trip-store-concurrency").toString().toPath()
        filesDirForTest = root
        AccountFiles.migrate(fileSystem, root)
        fileSystem.createDirectories(accountDir())
    }

    @AfterTest
    fun putTheGlobalsBack() {
        fileSystem.deleteRecursively(root)
        filesDirForTest = null
        AccountFiles.resetMigratedForTest()
        TraceStore.reset()
        RiderTotals.reset()
    }

    private fun trip(startTimeMs: Long, twistiness: Double = 0.0) = Trip(
        startTimeMs = startTimeMs,
        endTimeMs = startTimeMs + 1,
        distanceMeters = 1200.0,
        topSpeedMps = 30.0,
        destinationLat = null,
        destinationLon = null,
        drivingStats = DrivingStats(hardBrakeCount = 2, twistinessScore = twistiness),
    )

    private fun json(trips: List<Trip>) = buildJsonArray { trips.forEach { add(TripStore.encode(it)) } }.string()

    private fun givenTrips(trips: List<Trip>) = accountFile("trips.json").writeText(json(trips))

    /** Runs [once] for each round while another thread keeps calling [meanwhile],
     *  and rethrows what either threw. Free-running rather than in step: paired
     *  starts put the same instants side by side every round. */
    private fun race(once: (Int) -> Unit, meanwhile: (Int) -> Unit) {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val together = CyclicBarrier(2)
            val rounds = pool.submit { together.await(); repeat(ROUNDS, once) }
            val rival = pool.submit {
                together.await()
                var i = 0
                while (!rounds.isDone) {
                    meanwhile(i++)
                    // The lock is unfair: without a gap this thread retakes it
                    // at once and the other one hardly runs.
                    Thread.sleep(1)
                }
            }
            rounds.get()
            rival.get()
        } finally {
            pool.shutdownNow()
        }
    }

    /** Rides already on the server, and the rides saved while the race runs. */
    private val synced = List(ROUNDS) { trip(1_000L + it) }
    private val fresh = List(ROUNDS) { trip(1_000_000L + it) }

    private fun starts(trips: List<Trip>) = trips.map { it.startTimeMs }.toSet()

    @Test
    fun aRideSavedWhileASyncWritesBackIsKept() {
        givenTrips(synced)
        val server = json(synced)

        race({ TripStore.save(fresh[it]) }, { TripStore.replaceRaw(server, starts(synced)) })

        assertEquals(starts(synced + fresh), starts(TripStore.load()), "a ride saved during the write-back was lost")
    }

    @Test
    fun aRideSavedWhileAnotherChangesVehicleIsKept() {
        givenTrips(synced)

        race(
            { TripStore.save(fresh[it]) },
            { TripStore.updateMode(synced[it % ROUNDS].startTimeMs, TravelMode.MOTO) },
        )

        assertEquals(starts(synced + fresh), starts(TripStore.load()), "a ride saved during a vehicle change was lost")
    }

    @Test
    fun aVehicleChangeMadeWhileASyncWritesBackIsKept() {
        // The server already holds this one's change, so every write-back clears
        // its pending edit and rewrites edited_modes.json under the other thread.
        val accepted = trip(1L).copy(mode = TravelMode.MOTO)
        givenTrips(synced + accepted)
        val server = json(synced + accepted)
        fun syncBack() = TripStore.replaceRaw(server, starts(synced + accepted))

        race(
            { TripStore.updateMode(synced[it].startTimeMs, TravelMode.MOTO) },
            { TripStore.updateMode(accepted.startTimeMs, TravelMode.MOTO); syncBack() },
        )
        syncBack()

        val reverted = starts(TripStore.load().filter { it.mode != TravelMode.MOTO })
        assertTrue(reverted.isEmpty(), "the write-back reverted vehicle changes: $reverted")
    }

    @Test
    fun aDeletionMadeWhileAnotherDevicesDeletionsArriveIsKept() {
        givenTrips(synced)

        race(
            { TripStore.delete(synced[it].startTimeMs) },
            { TripStore.addTombstones(listOf(1_000_000L + it)) },
        )

        val dropped = starts(synced) - TripStore.deletedStartTimes()
        assertTrue(dropped.isEmpty(), "deletions were dropped: $dropped")
    }

    // --- the twistiness score a sync overtook -------------------------------

    private val scored = trip(1_000L, twistiness = 7.5)
    private val other = trip(2_000L)

    /** The server's copies, uploaded before [scored] had its score. */
    private fun syncBack() =
        TripStore.replaceRaw(json(listOf(trip(1_000L), other)), setOf(1_000L, 2_000L))

    private fun storedStats() = TripStore.load().single { it.startTimeMs == 1_000L }.drivingStats

    @Test
    fun aScoreTheServerHasNotSeenSurvivesTheWriteBack() {
        givenTrips(listOf(scored, other))

        syncBack()

        assertEquals(scored.drivingStats, storedStats(), "the sync reset the twistiness score")
    }

    @Test
    fun aScoreTheServerHasNotSeenSurvivesBesideAPendingDeletion() {
        givenTrips(listOf(scored, other))
        TripStore.delete(2_000L)

        syncBack()

        assertEquals(scored.drivingStats, storedStats(), "the sync reset the twistiness score")
        assertEquals(setOf(1_000L), starts(TripStore.load()))
    }

    @Test
    fun aScoreTheServerHasNotSeenSurvivesBesideAPendingVehicleChange() {
        givenTrips(listOf(scored, other))
        TripStore.updateMode(1_000L, TravelMode.MOTO)

        syncBack()

        assertEquals(scored.drivingStats, storedStats(), "the sync reset the twistiness score")
        assertEquals(TravelMode.MOTO, TripStore.load().single { it.startTimeMs == 1_000L }.mode)
    }

    private companion object {
        const val ROUNDS = 150
    }
}

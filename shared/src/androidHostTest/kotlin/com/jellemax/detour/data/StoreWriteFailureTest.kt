package com.jellemax.detour.data

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import okio.FileHandle
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

/**
 * What [RouteStore], [SavedPlaces] and [SavedPlaceLabels] do when storage is
 * full (#1324). Android-only because [filesDirForTest] and [fileSystemForTest]
 * are what let a test drive the stores over real files and fail a write.
 */
class StoreWriteFailureTest {

    private lateinit var root: Path

    /** Reads work, every [writeAtomically] fails, as on a full disk. */
    private object FullDisk : ForwardingFileSystem(FileSystem.SYSTEM) {
        override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle =
            throw IOException("No space left on device")
    }

    @BeforeTest
    fun startInAnEmptyFilesDir() {
        root = Files.createTempDirectory("store-write-failure").toString().toPath()
        filesDirForTest = root
        AccountFiles.migrate(fileSystem, root)
        fileSystem.createDirectories(accountDir())
        resetStores()
    }

    @AfterTest
    fun putTheGlobalsBack() {
        fileSystemForTest = null
        resetStores()
        fileSystem.deleteRecursively(root)
        filesDirForTest = null
        AccountFiles.resetMigratedForTest()
    }

    private fun resetStores() {
        RouteStore.reset()
        SavedPlaces.reset()
        SavedPlaceLabels.reset()
    }

    private fun <T> onAFullDisk(block: () -> T): T {
        fileSystemForTest = FullDisk
        return try {
            block()
        } finally {
            fileSystemForTest = null
        }
    }

    private val at = LatLon(51.05, 3.72)

    private fun route(id: Long) = SavedRoute(
        id = id,
        name = "route $id",
        createdMs = id,
        mode = TravelMode.CAR,
        stops = listOf(RouteStop(LatLon(50.0, 3.0)), RouteStop(LatLon(50.1, 3.1))),
        polyline = emptyList(),
        distanceMeters = null,
        timeMs = null,
    )

    private fun placeIds() = SavedPlaces.places.value.map { it.id }.toSet()
    private fun routeIds() = RouteStore.routes.value.map { it.id }.toSet()

    @Test
    fun aFailedRouteWriteThrowsAndLeavesTheListAlone() {
        RouteStore.save(route(1))
        val before = RouteStore.routes.value

        onAFullDisk {
            assertFailsWith<IOException> { RouteStore.save(route(2)) }
            assertFailsWith<IOException> { RouteStore.rename(1, "renamed") }
            assertFailsWith<IOException> { RouteStore.remove(1) }
        }

        assertEquals(before, RouteStore.routes.value)
    }

    @Test
    fun aFailedPlaceWriteThrowsAndLeavesTheListAlone() {
        SavedPlaces.add("Gym", at, id = 1)
        val before = SavedPlaces.places.value

        onAFullDisk {
            assertFailsWith<IOException> { SavedPlaces.add("Cafe", at, id = 2) }
            assertFailsWith<IOException> { SavedPlaces.rename(1, "renamed") }
            assertFailsWith<IOException> { SavedPlaces.setKind(1, SavedPlaceKind.HOME) }
            assertFailsWith<IOException> { SavedPlaces.remove(1) }
        }

        assertEquals(before, SavedPlaces.places.value)
    }

    @Test
    fun anEditAfterAFailedRouteSyncKeepsTheStoredRoutes() {
        RouteStore.save(route(1))
        RouteStore.reset() // a sync on a cold start, before any screen loaded the store

        onAFullDisk {
            assertFailsWith<IOException> { RouteStore.replaceFromServer(buildJsonArray { }, emptyList()) }
        }
        assertFalse(RouteStore.loaded, "an unread list was marked loaded")
        RouteStore.save(route(2))

        RouteStore.reset()
        RouteStore.ensureLoaded()
        assertEquals(setOf(1L, 2L), routeIds())
    }

    @Test
    fun anEditAfterAFailedPlaceSyncKeepsTheStoredPlaces() {
        SavedPlaces.add("Gym", at, id = 1)
        SavedPlaces.reset() // a sync on a cold start, before any screen loaded the store

        onAFullDisk {
            assertFailsWith<IOException> { SavedPlaces.replaceFromServer("[]", "[]") }
        }
        assertFalse(SavedPlaces.loaded, "an unread list was marked loaded")
        SavedPlaces.add("Cafe", at, id = 2)

        SavedPlaces.reset()
        SavedPlaces.ensureLoaded()
        assertEquals(setOf(1L, 2L), placeIds())
    }

    @Test
    fun aSyncIntoAColdStorePublishesTheMergedList() {
        RouteStore.save(route(1))
        RouteStore.reset()
        SavedPlaces.add("Gym", at, id = 1)
        SavedPlaces.reset()

        RouteStore.replaceFromServer(buildJsonArray { add(route(2).toJson()) }, emptyList())
        SavedPlaces.replaceFromServer(encodeSavedPlaces(listOf(SavedPlace(2, "Cafe", at))), "[]")

        assertEquals(setOf(1L, 2L), routeIds())
        assertEquals(setOf(1L, 2L), placeIds())
    }

    @Test
    fun openingPlacesFromBeforeTheKindFieldWorksOnAFullDisk() {
        accountFile("saved_places.json").writeText("""[{"id":1,"name":"Home","lat":51.05,"lon":3.72}]""")

        onAFullDisk { SavedPlaces.ensureLoaded() }

        assertEquals(SavedPlaceKind.HOME, SavedPlaces.places.value.single().kind)
    }

    @Test
    fun aLabelThatCannotBeWrittenIsStillShown() = runBlocking {
        fileSystemForTest = FullDisk

        SavedPlaceLabels.put(1, "Kerkstraat, Gent, Belgium")
        SavedPlaceLabels.fill(listOf(SavedPlace(1, "Gym", at), SavedPlace(2, "Cafe", at))) { "Veldstraat, Gent, Belgium" }

        assertEquals(mapOf(1L to "Kerkstraat, Gent", 2L to "Veldstraat, Gent"), SavedPlaceLabels.labels.value)
    }
}

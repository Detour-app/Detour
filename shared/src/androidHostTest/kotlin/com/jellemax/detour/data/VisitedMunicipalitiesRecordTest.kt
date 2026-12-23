package com.jellemax.detour.data

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import okio.Path
import okio.Path.Companion.toPath

/**
 * [VisitedMunicipalities.record] over real files (#1164): the visited count
 * must not drop when [MunicipalityStore]'s boundaries do. Android-only because
 * [filesDirForTest] is what gives this target a files dir at all.
 */
class VisitedMunicipalitiesRecordTest {

    private lateinit var root: Path

    @BeforeTest
    fun startInAnEmptyFilesDir() {
        root = Files.createTempDirectory("visited-municipalities").toString().toPath()
        filesDirForTest = root
        AccountFiles.migrate(fileSystem, root)
        fileSystem.createDirectories(accountDir())
        VisitedMunicipalities.reset()
    }

    @AfterTest
    fun putTheGlobalsBack() {
        VisitedMunicipalities.reset()
        MunicipalityStore.reset()
        fileSystem.deleteRecursively(root)
        filesDirForTest = null
        AccountFiles.resetMigratedForTest()
    }

    private fun entry(id: Long, explored: Int = 3) =
        Coverage.Entry(name = "Town $id", exploredCells = explored, totalCells = 10, municipalityId = id)

    @Test
    fun aLaterRecordAddsToTheEarlierOneRatherThanReplacingIt() {
        assertEquals(3, VisitedMunicipalities.record(listOf(entry(1), entry(2), entry(3), entry(9, explored = 0))))

        assertEquals(4, VisitedMunicipalities.record(listOf(entry(4))))
    }

    @Test
    fun aRebuiltBoundaryCacheDoesNotLowerTheCount() {
        VisitedMunicipalities.record(listOf(entry(1), entry(2), entry(3)))

        // municipalities.json unreadable: no boundaries, so coverage is empty.
        MunicipalityStore.reset()
        assertEquals(3, VisitedMunicipalities.record(emptyList()))

        // And from disk, not just from the memo.
        VisitedMunicipalities.reset()
        assertEquals(3, VisitedMunicipalities.record(emptyList()))
    }

    @Test
    fun recordingNothingNewWritesNoFile() {
        VisitedMunicipalities.record(listOf(entry(1, explored = 0)))

        assertFalse(accountFile("visited-municipalities.json").exists())
    }
}

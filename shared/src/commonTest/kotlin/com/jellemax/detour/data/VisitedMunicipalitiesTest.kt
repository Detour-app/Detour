package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [VisitedMunicipalities.union], the pure half of the visited record (#1164).
 * The file half, and the count surviving a rebuilt boundary cache, are in
 * androidHostTest's `VisitedMunicipalitiesRecordTest`: only that target has a
 * files dir.
 */
class VisitedMunicipalitiesTest {

    private fun entry(id: Long, explored: Int = 3) =
        Coverage.Entry(name = "Town $id", exploredCells = explored, totalCells = 10, municipalityId = id)

    @Test
    fun aNewExploredIdIsAddedToTheKnownOnes() {
        val known = mapOf(1L to "Town 1", 2L to "Town 2", 3L to "Town 3")

        val grown = VisitedMunicipalities.union(known, listOf(entry(4)))

        assertEquals(setOf(1L, 2L, 3L, 4L), grown?.keys)
    }

    @Test
    fun anEntryWithNoExploredCellIsNotAVisit() {
        assertNull(VisitedMunicipalities.union(emptyMap(), listOf(entry(1, explored = 0))))
    }

    @Test
    fun nothingNewMeansNoGrowthSoNoWrite() {
        val known = mapOf(1L to "Town 1")

        assertNull(VisitedMunicipalities.union(known, listOf(entry(1))))
    }

    @Test
    fun anIdMissingFromCoverageIsKept() {
        val known = mapOf(1L to "Town 1", 2L to "Town 2")

        val grown = VisitedMunicipalities.union(known, listOf(entry(3)))

        assertEquals(setOf(1L, 2L, 3L), grown?.keys)
    }
}

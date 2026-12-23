package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pure halves of [MunicipalityBackfill] (#1165): which trace points a pass
 * looks up, and whether a pass is due. The pass itself needs a live
 * `/api/municipality`.
 */
class MunicipalityBackfillTest {

    /** A square from (50.0, 4.0) to (50.1, 4.1): five 0.02° buckets a side. */
    private val town = Municipality(
        id = 1,
        name = "Testville",
        rings = listOf(listOf(LatLon(50.0, 4.0), LatLon(50.0, 4.1), LatLon(50.1, 4.1), LatLon(50.1, 4.0))),
    )

    @Test
    fun aPointInsideAKnownBoundaryIsNotLookedUp() {
        val points = listOf(LatLon(50.05, 4.05), LatLon(50.051, 4.051))

        assertEquals(emptyList(), MunicipalityBackfill.candidates(points, listOf(town)))
    }

    @Test
    fun twoPointsInOneBucketGiveOneCandidateTheFirst() {
        val first = LatLon(50.201, 4.201)
        val points = listOf(first, LatLon(50.205, 4.205), LatLon(50.209, 4.209))

        assertEquals(listOf(first), MunicipalityBackfill.candidates(points, listOf(town)))
    }

    @Test
    fun aPointInANewBucketGivesASecondCandidate() {
        val a = LatLon(50.201, 4.201)
        val b = LatLon(50.231, 4.201) // 0.03° north: the next bucket over

        assertEquals(listOf(a, b), MunicipalityBackfill.candidates(listOf(a, LatLon(50.202, 4.202), b), listOf(town)))
    }

    @Test
    fun aBucketStraddlingAKnownBorderYieldsItsFirstUncoveredPoint() {
        // North edge at 50.09, mid-bucket (50.08-50.10): the first point is
        // inside the town, the second in the same bucket just outside it.
        val shortTown = Municipality(
            id = 3,
            name = "Shortville",
            rings = listOf(listOf(LatLon(50.0, 4.0), LatLon(50.0, 4.1), LatLon(50.09, 4.1), LatLon(50.09, 4.0))),
        )
        val inside = LatLon(50.085, 4.095)
        val outside = LatLon(50.095, 4.095)
        assertEquals(MunicipalityStore.missKey(inside), MunicipalityStore.missKey(outside))

        assertEquals(listOf(outside), MunicipalityBackfill.candidates(listOf(inside, outside), listOf(shortTown)))
    }

    @Test
    fun noMarkerMeansAPassIsDue() {
        assertTrue(MunicipalityBackfill.isDue(boundaries = 40, markerBoundaries = null))
    }

    @Test
    fun aShrunkCacheMeansAPassIsDue() {
        assertTrue(MunicipalityBackfill.isDue(boundaries = 0, markerBoundaries = 80))
    }

    @Test
    fun aCompletedPassIsNotRerunEvenWhenAVisitedIdNeverResolvesAgain() {
        // Visited holds id 2, merged away server-side: no pass can bring it
        // back. The marker is the cache size the completed pass ended with,
        // and the visited set is not an input, so the next sync does not
        // start another pass.
        val visited = VisitedMunicipalities.union(
            mapOf(2L to "Merged away"),
            listOf(Coverage.Entry(town.name, exploredCells = 3, totalCells = 10, municipalityId = town.id)),
        )
        assertEquals(setOf(1L, 2L), visited?.keys)
        val afterPass = listOf(town).size

        assertFalse(MunicipalityBackfill.isDue(boundaries = afterPass, markerBoundaries = afterPass))
    }
}

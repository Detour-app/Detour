package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [Municipality.contains]: one even-odd count over every ring together, so a second ring inside
 * the first is a hole, and each ring closes from its last point back to its first.
 */
class MunicipalityContainsTest {

    /** A square whose implicit closing segment (last point to first) is the east side. */
    private fun square(south: Double, west: Double, size: Double) = listOf(
        LatLon(south + size, west + size),
        LatLon(south + size, west),
        LatLon(south, west),
        LatLon(south, west + size),
    )

    private fun town(vararg rings: List<LatLon>) = Municipality(1, "Town", rings.toList())

    @Test
    fun aPointWhoseRayOnlyCrossesTheClosingSegmentIsInside() {
        assertTrue(town(square(50.0, 4.0, 0.1)).contains(LatLon(50.05, 4.05)))
    }

    @Test
    fun aPointInTheBoundingBoxButOutsideTheBoundaryIsOutside() {
        // An L: the north-east quarter of the box is not part of the town.
        val town = town(
            listOf(
                LatLon(50.0, 4.0), LatLon(50.0, 4.1), LatLon(50.05, 4.1),
                LatLon(50.05, 4.05), LatLon(50.1, 4.05), LatLon(50.1, 4.0),
            ),
        )
        assertFalse(town.contains(LatLon(50.075, 4.075)))
        assertTrue(town.contains(LatLon(50.075, 4.025)))
        assertTrue(town.contains(LatLon(50.025, 4.075)))
    }

    @Test
    fun aPointInAHoleIsOutsideAndTheLandAroundItIsInside() {
        val town = town(square(50.0, 4.0, 0.1), square(50.04, 4.04, 0.02))
        assertFalse(town.contains(LatLon(50.05, 4.05)), "the hole counted as part of the town")
        // West of the hole the ray crosses both its sides and the outer one; east only the outer.
        assertTrue(town.contains(LatLon(50.05, 4.02)))
        assertTrue(town.contains(LatLon(50.05, 4.08)))
    }

    @Test
    fun aPointInASeparateExclaveIsInsideAndTheGapIsNot() {
        val town = town(square(50.0, 4.0, 0.1), square(50.0, 4.2, 0.1))
        assertTrue(town.contains(LatLon(50.05, 4.25)))
        assertFalse(town.contains(LatLon(50.05, 4.15)))
    }
}

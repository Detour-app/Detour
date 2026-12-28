package com.jellemax.detour.car

import com.jellemax.detour.data.LatLon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Google's Android Auto review: "Navigate to X" has to search or route. */
class CarNavIntentTest {

    @Test
    fun plainGeoPointRoutes() {
        assertEquals(CarNavTarget.Place(LatLon(51.2194, 4.4025), null), CarNavIntent.parse("geo:51.2194,4.4025"))
    }

    @Test
    fun zeroPointWithCoordinateQueryRoutesWithItsLabel() {
        assertEquals(
            CarNavTarget.Place(LatLon(51.2194, 4.4025), "Grote Markt"),
            CarNavIntent.parse("geo:0,0?q=51.2194,4.4025(Grote+Markt)"),
        )
    }

    @Test
    fun zeroPointWithWordsSearches() {
        assertEquals(CarNavTarget.Query("Grote Markt Antwerpen"), CarNavIntent.parse("geo:0,0?q=Grote+Markt+Antwerpen"))
        assertEquals(CarNavTarget.Query("Gent Sint-Pieters"), CarNavIntent.parse("geo:0,0?q=Gent%20Sint-Pieters"))
    }

    @Test
    fun realPointWithWordsRoutesThereNamedByTheWords() {
        assertEquals(
            CarNavTarget.Place(LatLon(50.85, 4.35), "Brussels"),
            CarNavIntent.parse("geo:50.85,4.35?q=Brussels"),
        )
    }

    @Test
    fun ourOwnHandoffFormatParses() {
        assertEquals(CarNavTarget.Place(LatLon(50.0, 5.0), null), CarNavIntent.parse("geo:50.0,5.0?q=50.0,5.0"))
    }

    @Test
    fun googleNavigationScheme() {
        val parsed = CarNavIntent.parse("google.navigation:q=Leuven+station&mode=d")
        assertEquals(CarNavTarget.Query("Leuven station"), parsed)
        assertEquals(CarNavTarget.Place(LatLon(50.88, 4.7), null), CarNavIntent.parse("google.navigation:q=50.88,4.7"))
    }

    @Test
    fun uncertaintyParameterIsIgnored() {
        assertEquals(CarNavTarget.Place(LatLon(50.0, 4.0), null), CarNavIntent.parse("geo:50.0,4.0;u=35"))
    }

    @Test
    fun nothingUsable() {
        assertNull(CarNavIntent.parse(null))
        assertNull(CarNavIntent.parse(""))
        assertNull(CarNavIntent.parse("geo:0,0"))
        assertNull(CarNavIntent.parse("geo:95,4"))
        assertNull(CarNavIntent.parse("https://example.com"))
        assertTrue(CarNavIntent.parse("geo:0,0?q=") == null)
    }

    @Test
    fun aPointStartsUnlessOnlyTheRouteWasAskedFor() {
        fun starts(data: String) = (CarNavIntent.parse(data) as CarNavTarget.Place).startNow
        assertTrue(starts("geo:51.2194,4.4025"))
        assertTrue(starts("geo:0,0?q=51.2194,4.4025(Grote+Markt)&mode=d&intent=navigation"))
        assertTrue(starts("google.navigation:q=51.2194,4.4025"))
        assertEquals(false, starts("geo:0,0?q=51.2194,4.4025&intent=directions"))
        assertEquals(false, starts("geo:0,0?q=51.2194,4.4025&intent=add_a_stop"))
    }
}

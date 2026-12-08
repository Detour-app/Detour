package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The on-disk form and the short label of [SavedPlaceLabels] (#1155). The
 * store's file half needs a platform file system this target does not have;
 * its reset on a session change is pinned in [SessionSwitchTest].
 */
class SavedPlaceLabelsTest {

    @Test
    fun labelsSurviveAnEncodeDecodeRoundTrip() {
        val labels = mapOf(1L to "Kerkstraat 5, Gent", 1_712_000_000_000L to "Markt, Brugge")
        assertEquals(labels, decodePlaceLabels(encodePlaceLabels(labels)))
    }

    @Test
    fun theFileIsAnArrayOfIdAndLabel() {
        assertEquals("""[{"id":7,"label":"Markt, Brugge"}]""", encodePlaceLabels(mapOf(7L to "Markt, Brugge")))
    }

    @Test
    fun aRowWithoutALabelIsSkippedSoThePlaceIsLookedUpAgain() {
        assertEquals(mapOf(2L to "Gent"), decodePlaceLabels("""[{"id":1,"label":""},{"id":3},{"id":2,"label":"Gent"}]"""))
    }

    @Test
    fun anEmptyCacheDecodesToNoLabels() {
        assertEquals(emptyMap(), decodePlaceLabels("[]"))
    }

    @Test
    fun theShortLabelDropsTheCountry() {
        assertEquals("Kerkstraat 5, Gent", shortPlaceLabel("Kerkstraat 5, Gent, België"))
    }

    @Test
    fun aTwoPartNameIsKeptWholeBecauseItMayHaveNoCountry() {
        assertEquals("Kerkstraat, Gent", shortPlaceLabel("Kerkstraat, Gent"))
        assertEquals("Gent", shortPlaceLabel("Gent"))
    }

    @Test
    fun aBlankNameHasNoLabel() {
        assertNull(shortPlaceLabel(" , "))
    }

    @Test
    fun resetDropsTheLabelsAndTheLatch() {
        SavedPlaceLabels.loaded = true
        SavedPlaceLabels._labels.value = mapOf(1L to "Gent")
        SavedPlaceLabels.reset()
        assertEquals(false, SavedPlaceLabels.loaded)
        assertEquals(emptyMap(), SavedPlaceLabels.labels.value)
    }
}

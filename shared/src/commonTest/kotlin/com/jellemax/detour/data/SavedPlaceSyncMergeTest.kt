package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The write-back half of saved-place sync (#1296): what
 * [SavedPlaces.replaceFromServer] keeps when the server's union comes back.
 * Tested through the pure [mergeServerPlaces] and [placesAfterSync], since the
 * store's file I/O needs a platform Context.
 */
class SavedPlaceSyncMergeTest {

    private fun place(id: Long, name: String, kind: SavedPlaceKind = SavedPlaceKind.NONE) =
        SavedPlace(id, name, LatLon(50.85, 5.69), kind)

    private fun homes(places: List<SavedPlace>) =
        places.filter { it.kind == SavedPlaceKind.HOME }.map { it.id }

    @Test fun aPlaceAddedWhileTheSyncWasOutIsKept() {
        val uploaded = listOf(place(1, "Gym"))
        val merged = mergeServerPlaces(uploaded, uploaded, uploaded + place(2, "Aunt"), emptySet())
        assertEquals(listOf("Aunt", "Gym"), merged.map { it.name })
    }

    @Test fun aRenameMadeWhileTheSyncWasOutWinsOverTheServerCopy() {
        val uploaded = listOf(place(1, "Old"))
        val merged = mergeServerPlaces(uploaded, uploaded, listOf(place(1, "New")), emptySet())
        assertEquals(listOf("New"), merged.map { it.name })
    }

    @Test fun aKindChangeMadeWhileTheSyncWasOutWinsOverTheServerCopy() {
        val uploaded = listOf(place(1, "Gym"))
        val local = listOf(place(1, "Gym", SavedPlaceKind.FAVOURITE))
        assertEquals(local, mergeServerPlaces(uploaded, uploaded, local, emptySet()))
    }

    @Test fun anUnchangedPlaceTakesTheServerCopy() {
        val uploaded = listOf(place(1, "Stale"))
        val server = listOf(place(1, "Renamed elsewhere"))
        assertEquals(server, mergeServerPlaces(server, uploaded, uploaded, emptySet()))
    }

    @Test fun aPlaceOnlyTheServerHoldsIsAdded() {
        val uploaded = listOf(place(1, "Gym"))
        val merged = mergeServerPlaces(uploaded + place(2, "Aunt"), uploaded, uploaded, emptySet())
        assertEquals(listOf(2L, 1L), merged.map { it.id })
    }

    @Test fun aPlaceDeletedWhileTheSyncWasOutStaysDeleted() {
        val uploaded = listOf(place(1, "Gym"), place(2, "Aunt"))
        val merged = mergeServerPlaces(uploaded, uploaded, listOf(place(2, "Aunt")), setOf(1L))
        assertEquals(listOf(2L), merged.map { it.id })
    }

    // --- one Home, one Work ------------------------------------------------

    @Test fun aHomeSetWhileTheSyncWasOutReplacesTheServersOldHome() {
        // "A flat" sorts first, so name order alone would keep the old Home.
        val uploaded = listOf(place(1, "A flat", SavedPlaceKind.HOME), place(2, "New house"))
        val local = withKind(uploaded, id = 2, kind = SavedPlaceKind.HOME)
        assertEquals(listOf(2L), homes(mergeServerPlaces(uploaded, uploaded, local, emptySet())))
    }

    @Test fun aHomeSetWhileTheSyncWasOutBeatsAHomeFromAnotherDevice() {
        val uploaded = listOf(place(2, "New house"))
        val local = withKind(uploaded, id = 2, kind = SavedPlaceKind.HOME)
        val server = listOf(place(3, "A flat", SavedPlaceKind.HOME)) + uploaded
        val merged = mergeServerPlaces(server, uploaded, local, emptySet())
        assertEquals(listOf(2L), homes(merged))
        assertEquals(listOf("A flat", "New house"), merged.map { it.name })
    }

    // --- the stored text ---------------------------------------------------

    @Test fun anUploadWithoutKindsIsMigratedBeforeItIsCompared() {
        // The file was uploaded before the kind field was added to it, and
        // ensureLoaded rewrote it with kinds during the round trip. That is not
        // an edit, so the server's copy is still taken.
        val uploaded = """[{"id":1,"name":"Home","lat":50.85,"lon":5.69}]"""
        val local = encodeSavedPlaces(decodeSavedPlaces(uploaded).first)
        val server = listOf(place(1, "Huis", SavedPlaceKind.HOME))
        assertEquals(server, placesAfterSync(encodeSavedPlaces(server), uploaded, local, emptySet()))
    }

    @Test fun anUnreadableLocalFileIsNotWrittenOver() {
        val server = encodeSavedPlaces(listOf(place(1, "Gym")))
        assertNull(placesAfterSync(server, server, "[{\"id\":1,", emptySet()))
    }

    @Test fun aMalformedServerAnswerChangesNothing() {
        val local = encodeSavedPlaces(listOf(place(1, "Gym")))
        assertNull(placesAfterSync("{", local, local, emptySet()))
    }
}

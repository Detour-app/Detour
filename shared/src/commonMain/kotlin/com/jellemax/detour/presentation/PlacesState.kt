package com.jellemax.detour.presentation

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.SavedPlace
import com.jellemax.detour.data.SavedPlaceKind

/**
 * One saved place as the list renders it.
 *
 * @property subtitle where the place is — "Kerkstraat, Gent" — or its
 *   coordinates while it has no label (#1155).
 * @property distanceMeters from the rider's position; null without one.
 */
data class PlaceRow(
    val id: Long,
    val name: String,
    val subtitle: String,
    val kind: SavedPlaceKind,
    val distanceMeters: Double? = null,
)

/**
 * Marks whether the Saved places screen's initial disk read has completed.
 * [PlacesPresenter]'s KDoc explains why this is all `state` carries.
 */
data class PlacesState(
    val loaded: Boolean = false,
)

/**
 * Pure map from stored places to display rows. Returns the list directly, not
 * wrapped in [PlacesState] — [PlacesState] only tracks the initial-load flag,
 * which this mapper has no opinion on. See [PlacesPresenter]'s KDoc.
 *
 * The store already sorts by lowercased name, so this deliberately preserves
 * its order rather than sorting again — a second ordering here could disagree
 * with the map's shortcut chips, which read the same store.
 */
fun placesStateFrom(
    places: List<SavedPlace>,
    labels: Map<Long, String>,
    here: LatLon?,
): List<PlaceRow> = places.map { p ->
    PlaceRow(
        id = p.id,
        name = p.name,
        // The label from SavedPlaceLabels; coordinates only until it has one.
        // Coordinates deliberately keep '.' whatever the rider's separator
        // setting says — see [formatCoordinatePair], which is why this mapper
        // takes no separator to pass on. The distance is formatted by the
        // screen, which owns the separator.
        subtitle = labels[p.id] ?: formatCoordinatePair(p.location.lat, p.location.lon),
        kind = p.kind,
        distanceMeters = here?.let { RoadRoulette.distanceMeters(it, p.location) },
    )
}

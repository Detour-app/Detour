package com.jellemax.detour.data

/**
 * A routed line together with what it was asked for: the points it runs
 * through, in order, and the vehicle.
 *
 * The route editor re-routes in the background, so the line it holds can be
 * older than the stops on screen: a request still running, or one that failed
 * offline. Saving the two side by side stored the old route's line, distance
 * and time under the new stops, and nothing repaired it until the next edit
 * online (#1323). [takeIfFor] is the check that stops that.
 *
 * The avoid settings also change the line but are not stored on a
 * [SavedRoute], so they are deliberately not part of the match.
 */
data class RoutedLine(
    val through: List<LatLon>,
    val mode: TravelMode,
    val polyline: List<LatLon>,
    val distanceMeters: Double?,
    val timeMs: Long?,
) {
    /** This line if it was routed through [stops] for [mode], else null. Stop
     *  names don't count: a renamed stop is still the same place. */
    fun takeIfFor(stops: List<RouteStop>, mode: TravelMode): RoutedLine? =
        takeIf { mode == this.mode && stops.map { it.at } == through }

    companion object {
        /** The line [route] was saved with, taken as routed for its own stops. */
        fun of(route: SavedRoute): RoutedLine = RoutedLine(
            through = route.stops.map { it.at },
            mode = route.mode,
            polyline = route.polyline,
            distanceMeters = route.distanceMeters,
            timeMs = route.timeMs,
        )
    }
}

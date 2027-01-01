package com.jellemax.detour.ui

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.TravelMode

/** Where Start goes: a [destination], or a loop's [route] from [origin]. */
internal data class NavTarget(
    val destination: LatLon?,
    val route: List<LatLon>?,
    val origin: LatLon?,
    val mode: TravelMode,
) {
    val roundTrip: Boolean get() = route != null && origin != null
}

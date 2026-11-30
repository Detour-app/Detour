package com.jellemax.detour.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.jellemax.detour.data.Groups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The active convoy's display name, for the convoy pill. */
@Composable
internal fun MapConvoyName(s: MapScreenState, activeConvoyId: String?) {
    // ConvoyLiveClient only knows the id it's connected to; resolve it to a
    // name for display by asking the same list FriendsScreen uses.
    LaunchedEffect(activeConvoyId) {
        val id = activeConvoyId
        s.convoyName = if (id == null) null else withContext(Dispatchers.IO) {
            try {
                Groups.list("convoy").find { it.id == id }?.name
            } catch (e: Exception) {
                null
            }
        }
    }
}

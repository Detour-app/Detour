package com.jellemax.detour.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.GeocodeResult
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.SavedPlaceKind
import com.jellemax.detour.data.SavedPlaceLabels
import com.jellemax.detour.data.SavedPlaces
import com.jellemax.detour.presentation.PlaceRow
import com.jellemax.detour.presentation.PlacesPresenter
import com.jellemax.detour.presentation.SearchState
import com.jellemax.detour.presentation.placesStateFrom
import com.jellemax.detour.tracking.TripTrackingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Manage shortcut locations: add by searching an address, rename, delete. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavedPlacesScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val presenter = remember { PlacesPresenter() }
    val state by presenter.state.collectAsStateWithLifecycle()
    // PlacesPresenter.refresh() is `suspend` but never actually suspends — it
    // blocks on disk internally (SavedPlaces.ensureLoaded()), so this hop to
    // Dispatchers.IO is what keeps that off the main thread. See its KDoc.
    // fillLabels() reverse-geocodes the places still without a label, after the
    // load so the list shows (with coordinates for those) while it runs.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            presenter.refresh()
            presenter.fillLabels()
        }
    }

    // The row list is derived here from SavedPlaces.places directly rather
    // than from presenter.state. add/rename/remove below are synchronous
    // mutations that write straight through that StateFlow before returning;
    // presenter.state only ever tracks whether the initial load happened, so
    // reading a cached list from it would leave the screen stale after any of
    // the three — see PlacesPresenter's KDoc. state.loaded (which DOES only
    // change once, at the initial load) still gates the empty-state text
    // below so it doesn't flash before that first read completes.
    val places by SavedPlaces.places.collectAsStateWithLifecycle()
    val labels by SavedPlaceLabels.labels.collectAsStateWithLifecycle()
    // The distance on each row is measured from the tracker's last fix; with
    // none yet the rows simply have no distance.
    val fix by TripTrackingService.lastFix.collectAsStateWithLifecycle()
    val here = fix?.let { LatLon(it.lat, it.lon) }
    val rows = remember(places, labels, here) { placesStateFrom(places, labels, here) }

    val context = LocalContext.current
    val messages = LocalAppMessages.current
    var addOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<PlaceRow?>(null) }
    var deleting by remember { mutableStateOf<PlaceRow?>(null) }
    var menuOpenFor by remember { mutableStateOf<Long?>(null) }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            SubScreenTopBar(stringResource(R.string.places_title), onBack, scrollBehavior) {
                IconButton(onClick = { addOpen = true }, modifier = Modifier.padding(end = 8.dp)) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.places_add))
                    }
                }
            }
        },
    ) { padding ->
        if (!state.loaded) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (rows.isEmpty()) {
            NoPlacesYet(Modifier.fillMaxSize().padding(padding))
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                ListCard {
                    rows.forEachIndexed { index, row ->
                        PlaceListRow(
                            row = row,
                            menuOpen = menuOpenFor == row.id,
                            onMenuOpenChange = { open -> menuOpenFor = if (open) row.id else null },
                            onSetKind = { kind ->
                                menuOpenFor = null
                                runCatching { SavedPlaces.setKind(row.id, kind) }
                                    .onFailure { messages.showError(context.getString(R.string.places_save_failed)) }
                            },
                            onRename = { menuOpenFor = null; editing = row },
                            onDelete = { menuOpenFor = null; deleting = row },
                        )
                        if (index < rows.lastIndex) {
                            CardDivider()
                        }
                    }
                }
            }
        }
    }

    if (addOpen) AddPlaceDialog(onDismiss = { addOpen = false })
    editing?.let { row -> RenameDialog(row, onDismiss = { editing = null }) }
    deleting?.let { row ->
        ConfirmDialog(
            title = stringResource(R.string.places_delete_title),
            text = stringResource(R.string.places_delete_text, row.name),
            confirmLabel = stringResource(R.string.places_delete),
            onConfirm = {
                runCatching { SavedPlaces.remove(row.id) }
                    .onFailure { messages.showError(context.getString(R.string.places_delete_failed)) }
            },
            onDismiss = { deleting = null },
        )
    }
}

/** Shown once the first load has landed and there is genuinely nothing to list. */
@Composable
private fun NoPlacesYet(modifier: Modifier = Modifier) {
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Rounded.Place, contentDescription = null,
            Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(R.string.places_empty_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.places_empty_text),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One saved place: icon, name, where it is, the distance from the rider on the
 * right when there is a fix, and an overflow menu for
 * rename/delete — reused inside [ListCard] with a divider between rows, the
 * same shell You's Rides list uses for its rows.
 *
 * The leading glyph and the overflow menu reflect the place's
 * [com.jellemax.detour.data.SavedPlaceKind]: Home, Work and Favourite each get
 * their own icon, and the menu marks or clears the kind — Home and Work are
 * singletons, so marking one moves it off whichever place held it before.
 */
@Composable
private fun PlaceListRow(
    row: PlaceRow,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onSetKind: (SavedPlaceKind) -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                kindIcon(row.kind), contentDescription = null,
                Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                row.name,
                style = DetourType.body,
                fontWeight = FontWeight.Medium,
            )
            Text(
                row.subtitle,
                style = DetourType.caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        row.distanceMeters?.let {
            Text(
                formatDistanceKm(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { onMenuOpenChange(true) }) {
                Icon(
                    Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.places_more_for, row.name),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { onMenuOpenChange(false) }) {
                if (row.kind != SavedPlaceKind.HOME) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.places_set_home)) },
                        onClick = { onSetKind(SavedPlaceKind.HOME) })
                }
                if (row.kind != SavedPlaceKind.WORK) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.places_set_work)) },
                        onClick = { onSetKind(SavedPlaceKind.WORK) })
                }
                if (row.kind == SavedPlaceKind.FAVOURITE) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.places_remove_favourite)) },
                        onClick = { onSetKind(SavedPlaceKind.NONE) })
                } else {
                    DropdownMenuItem(text = { Text(stringResource(R.string.places_add_favourite)) },
                        onClick = { onSetKind(SavedPlaceKind.FAVOURITE) })
                }
                if (row.kind == SavedPlaceKind.HOME || row.kind == SavedPlaceKind.WORK) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.places_clear_label)) },
                        onClick = { onSetKind(SavedPlaceKind.NONE) })
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.places_rename)) }, onClick = onRename)
                DropdownMenuItem(text = { Text(stringResource(R.string.places_delete)) }, onClick = onDelete)
            }
        }
    }
}

/** The leading glyph for a place, by its kind. A plain place keeps the pin. */
private fun kindIcon(kind: SavedPlaceKind) = when (kind) {
    SavedPlaceKind.HOME -> Icons.Rounded.Home
    SavedPlaceKind.WORK -> Icons.Rounded.Work
    SavedPlaceKind.FAVOURITE -> Icons.Rounded.Star
    SavedPlaceKind.NONE -> Icons.Rounded.Place
}

/** Why a finished place search listed nothing, or null when it has nothing to say. */
private fun placeSearchStatus(search: SearchState): Int? = when {
    search.failure != null -> R.string.places_search_failed
    search.noResults -> R.string.places_no_results
    else -> null
}

/** Stores [picked] as a place called [name], then runs [onSaved]; false when it could not be written. */
private fun savePlace(name: String, picked: GeocodeResult, onSaved: () -> Unit): Boolean {
    val id = System.currentTimeMillis()
    val saved = runCatching { SavedPlaces.add(name, picked.location, id) }.isSuccess
    if (saved) {
        onSaved()
        // The picked hit already names the place: label it now, no lookup. Not part of
        // `saved`: a retry over a lost label would add the place twice.
        SavedPlaceLabels.put(id, picked.name)
    }
    return saved
}

/** Search an address, name it, save it. Stays open and says so when the save fails. */
@Composable
private fun AddPlaceDialog(onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<GeocodeResult?>(null) }
    var failed by remember { mutableStateOf(false) }

    // Picking a result writes its name into the box. Only clear `picked` once
    // the box no longer reads what was picked, or the pick undoes itself.
    LaunchedEffect(query) {
        if (query != picked?.name) picked = null
    }

    // The shared search session (#1005). While the box holds a pick, it is asked
    // nothing: a blank query also cancels a lookup still in flight.
    val asked = if (picked != null && query == picked?.name) "" else query
    val session = rememberSearchSession(asked)
    val search by session.state.collectAsStateWithLifecycle()
    // Only what answers the box as it reads now, not the previous query's answer.
    val current = search.query == asked.trim()
    val searching = current && search.searching
    val results = if (current) search.results else emptyList()
    // Why the list below is empty, in the rider's words. Null while there is
    // nothing to say.
    val searchStatus = if (current) placeSearchStatus(search) else null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.places_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.places_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.places_address_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (searching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                val chosen = picked
                val status = searchStatus
                if (chosen != null) {
                    Text(
                        stringResource(R.string.places_selected, chosen.name),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                } else if (status != null) {
                    // Without this the spinner just stopped and the dialog sat
                    // empty, whether the geocoder had nothing or was unreachable.
                    Text(
                        stringResource(status),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    results.take(5).forEach { r ->
                        SearchResultRow(
                            r,
                            near = search.near,
                            onClick = { picked = r; query = r.name },
                            dense = true,
                        )
                    }
                }
                // inline: inside an AlertDialog, where a snackbar would draw under it.
                if (failed) DialogError(stringResource(R.string.places_save_failed))
            }
        },
        confirmButton = {
            val chosen = picked
            TextButton(
                onClick = { if (chosen != null) failed = !savePlace(name, chosen, onSaved = onDismiss) },
                enabled = chosen != null && name.isNotBlank(),
            ) { Text(stringResource(R.string.places_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.places_cancel)) } },
    )
}

/** Renames the place in [row]. Stays open and says so when the save fails. */
@Composable
private fun RenameDialog(row: PlaceRow, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(row.name) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.places_rename_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // inline: inside an AlertDialog, where a snackbar would draw under it.
                if (failed) DialogError(stringResource(R.string.places_save_failed))
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val saved = runCatching { SavedPlaces.rename(row.id, name) }.isSuccess
                    if (saved) onDismiss() else failed = true
                },
                enabled = name.isNotBlank(),
            ) { Text(stringResource(R.string.places_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.places_cancel)) } },
    )
}

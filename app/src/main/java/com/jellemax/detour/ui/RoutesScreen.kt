package com.jellemax.detour.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.Friends
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RiderRef
import com.jellemax.detour.data.RouteFiles
import com.jellemax.detour.data.RouteGpx
import com.jellemax.detour.data.RouteShare
import com.jellemax.detour.data.RouteStop
import com.jellemax.detour.data.RouteStore
import com.jellemax.detour.data.RoutingServer
import com.jellemax.detour.data.SavedRoute
import com.jellemax.detour.data.SavedSpins
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.presentation.RouteCard
import com.jellemax.detour.presentation.RoutesPresenter
import com.jellemax.detour.presentation.failureText
import com.jellemax.detour.presentation.fileFailureText
import com.jellemax.detour.presentation.gmapsTravelMode
import com.jellemax.detour.presentation.routeOpensExternally
import com.jellemax.detour.presentation.routesStateFrom
import com.jellemax.detour.presentation.thumbnailPoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Hands one exported route to whichever app the user picks — same shape as
 *  TripDetailScreen's shareGpxIntent, for a route file instead of a trip's. */
private fun shareRouteGpxIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
    type = RouteGpx.MIME_TYPE
    putExtra(Intent.EXTRA_STREAM, uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/**
 * Sends a multi-stop route to an external maps app with real via points, for
 * when there is no routing server to ride it in-app through its stops (#736):
 * the map's own external fallback hands over the destination alone. Google
 * Maps' directions URL takes up to 9 waypoints, the same cap navigateRoundTrip
 * (NavAppLaunch.kt) works under; unlike that one, this is a real point A → B
 * route rather than a loop back to the start.
 *
 * Returns an error message on failure (no app to open the link), null on
 * success, for the caller to show as an error (§5.4).
 */
private fun navigateStopsExternally(context: Context, stops: List<RouteStop>, mode: TravelMode): String? {
    val origin = stops.first().at
    val destination = stops.last().at
    val via = stops.subList(1, stops.size - 1).take(9)
    val waypointsParam = if (via.isEmpty()) "" else
        "&waypoints=" + Uri.encode(via.joinToString("|") { "${it.at.lat},${it.at.lon}" })
    val uri = Uri.parse(
        "https://www.google.com/maps/dir/?api=1" +
            "&origin=${origin.lat},${origin.lon}" +
            "&destination=${destination.lat},${destination.lon}" +
            "&travelmode=${gmapsTravelMode(mode)}" +
            waypointsParam
    )
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        null
    } catch (e: ActivityNotFoundException) {
        context.getString(R.string.routes_no_maps_app)
    }
}

/**
 * Rides a saved route the way Routes' action pill does; a planned ride's Start (#758) rides its
 * route the same way. [onRide] opens the map once the route is on it; [onStatus] gets a failure
 * the rider should read instead, or null. [serverUsable] is whether a routing server can ride it in-app.
 */
internal fun rideSavedRoute(
    context: Context,
    route: SavedRoute,
    loopRide: SavedLoopRide,
    serverUsable: Boolean,
    onStatus: (String?) -> Unit,
    onRide: () -> Unit,
) {
    // A saved spin loop rides in-app through its stops (#589).
    if (SavedSpins.isLoop(route)) {
        loopRide.start(route)
        return
    }
    // A planned route rides in-app through its middle stops too (#736) —
    // unless there is no server to route it, when only a maps app that
    // takes via points keeps them. Same predicate as the card's label.
    if (routeOpensExternally(route, serverUsable)) {
        onStatus(navigateStopsExternally(context, route.stops, route.mode))
    } else {
        seedRouteNavigation(route)
        onRide()
    }
}

/**
 * Saved multi-stop routes: create, navigate, rename, delete, share a GPX file,
 * save one to the device, and pull in whatever friends have shared. Follows
 * [SavedPlacesScreen]'s shape (top bar, empty state, dialogs) for the same
 * kind of list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutesScreen(
    onBack: () -> Unit,
    onCreateNew: () -> Unit,
    onEdit: (SavedRoute) -> Unit,
    onNavigate: () -> Unit,
    onOpenPlannedRides: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val presenter = remember { RoutesPresenter() }
    val presenterState by presenter.state.collectAsStateWithLifecycle()
    // RoutesPresenter.refresh() is `suspend` but never actually suspends — it
    // blocks on disk internally (RouteStore.ensureLoaded()), so this hop to
    // Dispatchers.IO is what keeps that off the main thread. See its KDoc.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { presenter.refresh() } }

    // The card list is derived here from RouteStore.routes directly rather
    // than from presenter.state. rename/remove below (and every other
    // mutation RouteStore exposes) are synchronous mutations that write
    // straight through that StateFlow before returning; presenter.state only
    // ever tracks whether the initial load happened, so reading a cached list
    // from it would leave the screen stale after any of them — see
    // RoutesPresenter's KDoc. presenterState.loaded (which DOES only change
    // once, at the initial load) still gates the loading spinner below so it
    // doesn't flash empty before that first read completes.
    val routes by RouteStore.routes.collectAsStateWithLifecycle()
    // Whether Ride can route in-app, re-read when a capabilities probe lands,
    // as the map reads it.
    val routingRevision by RoutingServer.revision.collectAsStateWithLifecycle()
    val serverUsable = remember(routingRevision) { RoutingServer.routingUsable(RoutingServer.load()) }
    val cards = remember(routes, serverUsable) { routesStateFrom(routes, serverUsable) }

    var renaming by remember { mutableStateOf<SavedRoute?>(null) }
    var deleting by remember { mutableStateOf<SavedRoute?>(null) }
    var sharingTo by remember { mutableStateOf<SavedRoute?>(null) }
    var menuOpenFor by remember { mutableStateOf<Long?>(null) }
    var barMenuOpen by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    // Every outcome below goes to the app snackbar (§5.4): a success with news
    // as a notice, a failure as an error.
    val messages = LocalAppMessages.current

    var exportTarget by remember { mutableStateOf<SavedRoute?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(RouteGpx.MIME_TYPE)
    ) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        // GPX for a route with a routed polyline can be thousands of
        // trackpoints; off the main thread the same way refresh() below does
        // its network + store work, so writing one doesn't jank a frame.
        scope.launch {
            try {
                withContext(Dispatchers.IO) { RouteFiles.export(context, uri, target) }
                messages.showNotice(context.getString(R.string.routes_exported, target.name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.showError(fileFailureText("Export", e))
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // RouteGpx.parseGpx runs several regex scans over the whole document —
        // fine for the small ConfigFile.kt does this pattern for, not fine for
        // a multi-thousand-point track on the main thread.
        scope.launch {
            try {
                val imported = withContext(Dispatchers.IO) { RouteFiles.import(context, uri) }
                if (imported != null) messages.showNotice(context.getString(R.string.routes_imported, imported.name))
                else messages.showError(context.getString(R.string.routes_import_unreadable))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.showError(fileFailureText("Import", e))
            }
        }
    }

    // A loop's "routing…" is progress, not news: an inline bar over the list
    // while the rider waits, gone once the map opens or routing fails — a
    // snackbar couldn't be retracted and would linger over the map. Its failure
    // is an error, without Retry: a re-run would launch on this screen's scope.
    var routingLoop by remember { mutableStateOf(false) }
    val loopRide = rememberSavedLoopRide(
        onStatus = { routingLoop = it != null },
        onRide = onNavigate,
        onError = messages::showError,
    )

    fun navigate(route: SavedRoute) =
        rideSavedRoute(context, route, loopRide, serverUsable, onStatus = { it?.let(messages::showError) }, onNavigate)

    fun shareFile(route: SavedRoute) {
        try {
            val uri = RouteFiles.writeForShare(context, route)
            context.startActivity(
                Intent.createChooser(shareRouteGpxIntent(uri), context.getString(R.string.routes_share_route)),
            )
        } catch (e: ActivityNotFoundException) {
            messages.showError(context.getString(R.string.routes_no_gpx_app))
        } catch (e: Exception) {
            // A write to our own cache (or FileProvider refusing the path), not
            // a picked file — e.message would only hand the rider a path.
            messages.showError(context.getString(R.string.routes_share_failed))
        }
    }

    // The pull itself, `suspend` so a Retry runs it in the app's scope (§5.4):
    // the screen may be gone by then, and only its `refreshing` write lands on
    // nobody — the pulled routes still reach RouteStore.
    suspend fun pull() {
        refreshing = true
        try {
            // Saving locally, minting a fresh id per route and draining the
            // server-side inbox all happen in RouteShare.pullInbox() now —
            // shared with iOS instead of each platform growing its own copy.
            val pulled = withContext(Dispatchers.IO) { RouteShare.pullInbox() }
            messages.showNotice(
                if (pulled == 0) context.getString(R.string.routes_pulled_none)
                else context.resources.getQuantityString(R.plurals.routes_pulled, pulled, pulled),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            messages.showError(failureText("Refresh", e)) { pull() }
        } finally {
            refreshing = false
        }
    }

    // Retry re-sends the same route: safe, a send (§5.4). Suspend for the same
    // reason as pull().
    suspend fun send(route: SavedRoute, username: String) {
        try {
            withContext(Dispatchers.IO) { RouteShare.share(username, route) }
            messages.showNotice(context.getString(R.string.routes_sent, route.name, username))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            messages.showError(failureText("Send", e)) { send(route, username) }
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            SubScreenTopBar(stringResource(R.string.routes_title), onBack, scrollBehavior) {
                // One labelled overflow rather than three bare icons (#1025): none of
                // calendar / refresh / file-up said what it did. A pull in flight still
                // shows next to it, since its result only arrives as a snackbar.
                if (refreshing) {
                    CircularProgressIndicator(Modifier.padding(horizontal = 12.dp).size(20.dp), strokeWidth = 2.dp)
                }
                Box(Modifier.padding(end = 4.dp)) {
                    IconButton(onClick = { barMenuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.routes_more))
                    }
                    DropdownMenu(expanded = barMenuOpen, onDismissRequest = { barMenuOpen = false }) {
                        // Planned rides (#633) sit next to Routes rather than in Social: a planned
                        // ride is a route with a date and company, and this is where riders pick routes.
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.planned_title)) },
                            leadingIcon = { Icon(Icons.Rounded.Event, contentDescription = null) },
                            onClick = { barMenuOpen = false; onOpenPlannedRides() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.routes_pull)) },
                            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                            enabled = !refreshing,
                            onClick = { barMenuOpen = false; scope.launch { pull() } },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.routes_import)) },
                            leadingIcon = { Icon(Icons.Rounded.UploadFile, contentDescription = null) },
                            onClick = { barMenuOpen = false; importLauncher.launch(RouteFiles.IMPORT_MIME_TYPES) },
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onCreateNew,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.routes_new)) },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        },
    ) { padding ->
        if (!presenterState.loaded) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (routes.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Rounded.Route, contentDescription = null,
                    Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(stringResource(R.string.routes_empty_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.routes_empty_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (routingLoop) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(routes.zip(cards), key = { (route, _) -> route.id }) { (route, card) ->
                        RouteCardItem(
                            card = card,
                            menuOpen = menuOpenFor == route.id,
                            onNavigate = { navigate(route) },
                            onOpenMenu = { menuOpenFor = route.id },
                            onDismissMenu = { menuOpenFor = null },
                            onRename = { menuOpenFor = null; renaming = route },
                            onEdit = { menuOpenFor = null; onEdit(route) },
                            onShareFile = { menuOpenFor = null; shareFile(route) },
                            onExport = {
                                menuOpenFor = null
                                exportTarget = route
                                exportLauncher.launch(RouteGpx.fileName(route))
                            },
                            onShareToFriend = { menuOpenFor = null; sharingTo = route },
                            onDelete = { menuOpenFor = null; deleting = route },
                        )
                    }
                }
            }
        }
    }

    SavedLoopJoinDialog(loopRide)
    renaming?.let { route ->
        RenameRouteDialog(
            initial = route.name,
            onSave = { name ->
                val saved = runCatching { RouteStore.rename(route.id, name) }.isSuccess
                if (saved) renaming = null
                saved
            },
            onDismiss = { renaming = null },
        )
    }
    deleting?.let { route ->
        ConfirmDialog(
            title = stringResource(R.string.routes_delete_title),
            text = stringResource(R.string.routes_delete_text, route.name),
            confirmLabel = stringResource(R.string.routes_delete),
            onConfirm = {
                runCatching { RouteStore.remove(route.id) }
                    .onFailure { messages.showError(context.getString(R.string.routes_delete_failed)) }
            },
            onDismiss = { deleting = null },
        )
    }
    sharingTo?.let { route ->
        ShareRouteToFriendDialog(
            onDismiss = { sharingTo = null },
            onShare = { username ->
                scope.launch {
                    send(route, username)
                    sharingTo = null
                }
            },
        )
    }
}

/**
 * One route card: a thumbnail strip over a name/subtitle/Ride-pill/overflow
 * detail row, per the prototype. Wrapped in [ListCard] for the shared
 * shell (20dp corners, surfaceContainerLow, faint outline) — Card clips its
 * content to that shape, which is what rounds the thumbnail's top corners.
 */
@Composable
private fun RouteCardItem(
    card: RouteCard,
    menuOpen: Boolean,
    onNavigate: () -> Unit,
    onOpenMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onRename: () -> Unit,
    onEdit: () -> Unit,
    onShareFile: () -> Unit,
    onExport: () -> Unit,
    onShareToFriend: () -> Unit,
    onDelete: () -> Unit,
) {
    ListCard {
        RouteThumbnail(card.polyline, Modifier.fillMaxWidth().height(96.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    card.name,
                    style = DetourType.body,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    card.subtitle,
                    style = DetourType.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RouteActionPill(opensExternally = card.opensExternally, onClick = onNavigate)
            Box {
                IconButton(onClick = onOpenMenu) {
                    Icon(
                        Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.routes_more_for, card.name),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = onDismissMenu) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes_rename)) }, onClick = onRename)
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes_edit)) }, onClick = onEdit)
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes_share_file)) }, onClick = onShareFile)
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes_export)) }, onClick = onExport)
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.routes_send_friend)) }, onClick = onShareToFriend,
                    )
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes_delete)) }, onClick = onDelete)
                }
            }
        }
    }
}

/** The filled action pill: 36dp tall, fully-rounded (18dp radius), primary
 *  background, per the prototype. "Ride", or "Open in Maps" when
 *  [opensExternally] — [routeOpensExternally] decides, and the same predicate
 *  decides what the tap does. */
@Composable
private fun RouteActionPill(opensExternally: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.primary)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Navigation, contentDescription = null,
            Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary,
        )
        Text(
            stringResource(if (opensExternally) R.string.routes_open_in_maps else R.string.routes_ride),
            color = MaterialTheme.colorScheme.onPrimary,
            style = DetourType.label,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * The 96dp thumbnail strip: [polyline] traced as a stroked path with its
 * first/last points marked, normalised into the strip's own pixel box by
 * [com.jellemax.detour.presentation.thumbnailPoints]. An empty polyline (an
 * imported route that has never been routed) draws nothing — there's no
 * shape to show yet, and inventing one would be the defect.
 */
@Composable
private fun RouteThumbnail(polyline: List<LatLon>, modifier: Modifier = Modifier) {
    val routeColor = routeInk()
    Box(modifier.background(MaterialTheme.colorScheme.surface)) {
        if (polyline.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val points = thumbnailPoints(
                    polyline, size.width.toDouble(), size.height.toDouble(), padding = 20.0,
                )
                if (points.isEmpty()) return@Canvas
                val path = Path()
                points.forEachIndexed { index, p ->
                    val offset = Offset(p.x.toFloat(), p.y.toFloat())
                    if (index == 0) path.moveTo(offset.x, offset.y) else path.lineTo(offset.x, offset.y)
                }
                drawPath(
                    path, routeColor,
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                val first = points.first()
                val last = points.last()
                drawCircle(routeColor, radius = 6.dp.toPx(), center = Offset(first.x.toFloat(), first.y.toFloat()))
                drawCircle(routeColor, radius = 6.dp.toPx(), center = Offset(last.x.toFloat(), last.y.toFloat()))
            }
        }
    }
}

/** [onSave] returns whether the new name was stored; if not, the dialog stays open and says so. */
@Composable
private fun RenameRouteDialog(initial: String, onSave: (String) -> Boolean, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.routes_rename_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // inline: inside an AlertDialog, where a snackbar would draw under it.
                if (failed) DialogError(stringResource(R.string.routes_rename_failed))
            }
        },
        confirmButton = {
            TextButton(onClick = { failed = !onSave(name) }, enabled = name.isNotBlank()) {
                Text(stringResource(R.string.routes_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.routes_cancel)) } },
    )
}

/** Picks an accepted friend to send a route to — the same friend list
 *  FriendsScreen shows, loaded fresh here since this dialog can open without
 *  ever having visited that screen. */
@Composable
private fun ShareRouteToFriendDialog(onDismiss: () -> Unit, onShare: (String) -> Unit) {
    var friends by remember { mutableStateOf<List<RiderRef>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            friends = withContext(Dispatchers.IO) { Friends.lists().friends }
        } catch (e: Exception) {
            error = failureText("Loading friends", e)
            friends = emptyList()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.routes_send_friend)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val list = friends
                val err = error
                when {
                    list == null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    err != null -> Text(err, color = MaterialTheme.colorScheme.error)
                    list.isEmpty() -> Text(stringResource(R.string.routes_no_friends))
                    else -> list.forEach { friend ->
                        Text(
                            friend.username,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onShare(friend.username) }
                                .padding(vertical = 10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.routes_cancel)) } },
    )
}

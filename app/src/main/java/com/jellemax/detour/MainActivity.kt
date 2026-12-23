package com.jellemax.detour

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.car.app.connection.CarConnection
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.jellemax.detour.nav.Destination
import com.jellemax.detour.nav.circleNotificationStack
import com.jellemax.detour.nav.convoyInviteStack
import com.jellemax.detour.nav.plannedRideNotificationStack
import com.jellemax.detour.nav.pop
import com.jellemax.detour.nav.push
import com.jellemax.detour.nav.returnToMap
import com.jellemax.detour.nav.tripNotificationStack
import com.jellemax.detour.nav.updateNotificationStack
import com.jellemax.detour.data.Oidc
import com.jellemax.detour.auth.PendingSignIn
import com.jellemax.detour.map.phoneDrivingLocked
import com.jellemax.detour.ble.BleNavServer
import com.jellemax.detour.data.Account
import com.jellemax.detour.data.Auth
import com.jellemax.detour.data.AuthException
import com.jellemax.detour.data.ConvoyJoinStore
import com.jellemax.detour.data.FeatureFlags
import com.jellemax.detour.data.Flag
import com.jellemax.detour.data.refreshQuietly
import com.jellemax.detour.data.runBackfillQuietly
import com.jellemax.detour.data.RouteStore
import com.jellemax.detour.data.RoutingServer
import com.jellemax.detour.data.RoutingSupport
import com.jellemax.detour.data.SyncClient
import com.jellemax.detour.data.SavedPlaces
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.Trip
import com.jellemax.detour.data.TripStore
import com.jellemax.detour.diag.PermissionEvents
import com.jellemax.detour.convoy.PendingConvoyInvite
import com.jellemax.detour.notif.CircleNotifyService
import com.jellemax.detour.notif.CircleSyncWorker
import com.jellemax.detour.notif.PendingCircleOpen
import com.jellemax.detour.notif.PendingMapOpen
import com.jellemax.detour.notif.PendingRideOpen
import com.jellemax.detour.notif.PendingTripOpen
import com.jellemax.detour.notif.PendingUpdateOpen
import com.jellemax.detour.notif.PlaceNotifications
import com.jellemax.detour.notif.Push
import com.jellemax.detour.presentation.failureText
import com.jellemax.detour.update.InstalledNotes
import com.jellemax.detour.update.ReopenNotification
import com.jellemax.detour.update.UpdateChecker
import com.jellemax.detour.ui.BadgesScreen
import com.jellemax.detour.ui.InstalledNotesDialog
import com.jellemax.detour.ui.CircleDetailScreen
import com.jellemax.detour.ui.currentStartupAsk
import com.jellemax.detour.ui.CirclesScreen
import com.jellemax.detour.ui.CoverageMapScreen
import com.jellemax.detour.ui.CrashPrompts
import com.jellemax.detour.ui.FriendsScreen
import com.jellemax.detour.ui.HistoryScreen
import com.jellemax.detour.ui.HubScreen
import com.jellemax.detour.ui.MapScreen
import com.jellemax.detour.ui.GraphiteDark
import com.jellemax.detour.ui.GraphiteLight
import com.jellemax.detour.ui.PlannedRideDetailScreen
import com.jellemax.detour.ui.PlannedRideEditorScreen
import com.jellemax.detour.ui.PlannedRidesScreen
import com.jellemax.detour.ui.ProfileScreen
import com.jellemax.detour.ui.RiderFocusHolder
import com.jellemax.detour.ui.RouteEditorScreen
import com.jellemax.detour.ui.RoutesScreen
import com.jellemax.detour.ui.SavedPlacesScreen
import com.jellemax.detour.ui.SettingsScreen
import com.jellemax.detour.ui.SettingsSpokeScreen
import com.jellemax.detour.ui.TripDetailScreen
import com.jellemax.detour.ui.LocalAppMessages
import com.jellemax.detour.ui.isAppDarkTheme
import com.jellemax.detour.ui.rememberAppMessages
import com.jellemax.detour.ui.rememberRetainedMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeSignInRedirect(intent)
        PlaceNotifications.takeOpenCircleId(intent)
        PendingTripOpen.take(intent)
        PendingRideOpen.take(intent)
        PendingUpdateOpen.take(intent)
        PendingMapOpen.take(intent)
        // A fresh launch only: a recreated activity holds the same intent (see take()).
        if (savedInstanceState == null) PendingConvoyInvite.take(intent)
        // The app is open, so an offer to reopen it is stale — whether it was
        // tapped, swiped, or ignored until the rider came back another way.
        ReopenNotification.cancel(this)
        enableEdgeToEdge()
        ColdStartTiming.timed("Settings.init") { Settings.init() }
        // After Settings.init, which the account bucket and server address read
        // from. Off the main thread: a cache read and a network round trip.
        FeatureFlags.refreshQuietly()
        if (Settings.externalDisplayEnabled.value) BleNavServer.start(this)
        // Cheap, synchronous no-op unless signed in with a server configured
        // (see the function's own doc) - safe to call unconditionally on
        // every app start, same as TripTrackingService.startMonitoring's own
        // call site would be if MapScreen didn't already own that one.
        ColdStartTiming.timed("CircleNotifyService.refresh") { CircleNotifyService.refresh(this) }
        CircleSyncWorker.schedule(this)
        // Register this install's push token if FCM is configured and signed in —
        // a cheap no-op otherwise (see Push.refresh). Sibling of the line above.
        ColdStartTiming.timed("Push.refresh") { Push.refresh(this) }
        // Ask the server what it can do, then decide again which transport
        // carries circle events. Off the cold-start path deliberately: it is a
        // network round trip, and the line above has already made the decision
        // from the last answer. This one only corrects it — a deployment that
        // has since been given (or stripped of) Firebase credentials.
        lifecycleScope.launch {
            runCatching { RoutingServer.probeCapabilities() }
            CircleNotifyService.refresh(this@MainActivity)
        }
        // Which avoid options the routing graph can honour (#587), read
        // synchronously by every routing request. Its own launch so a slow
        // routing server can't hold up the transport decision above.
        lifecycleScope.launch { runCatching { RoutingSupport.refresh() } }
        // MapLibre must be initialised before any MapView is created. No API key:
        // OpenFreeMap tiles are keyless, so no token provider is needed.
        ColdStartTiming.timed("MapLibre.getInstance") { MapLibre.getInstance(this) }
        setContent {
            val theme by Settings.theme.collectAsStateWithLifecycle()
            val dark = isAppDarkTheme(theme)
            // Status bar icons need to read against the map behind them: dark
            // icons over the light theme's pale map, light icons over the dark
            // theme's near-black one. Keyed on the same day/night decision the
            // app theme itself just made, so the two can never disagree.
            SideEffect {
                WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !dark
            }
            // The Graphite identity — a fixed amber-on-graphite scheme so the app
            // (and the watch) share one look, instead of the wallpaper's colours.
            MaterialTheme(colorScheme = if (dark) GraphiteDark else GraphiteLight) {
                Surface {
                    // Android Auto guideline: no phone interaction while the
                    // car is projecting. The car screens carry the whole drive.
                    // An overlay, not a swap: AppRoot stays composed underneath
                    // so its map, back stack and any phone nav survive a connect.
                    val locked = rememberPhoneDrivingLocked()
                    Box(
                        Modifier.fillMaxSize().then(if (locked) Modifier.clearAndSetSemantics {} else Modifier),
                        propagateMinConstraints = true,
                    ) { AppRoot() }
                    if (locked) PhoneDrivingLock()
                }
            }
        }
    }

    // singleTop means the sign-in redirect, which arrives while the app is
    // already open behind the browser, is delivered here rather than to onCreate.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeSignInRedirect(intent)
        PlaceNotifications.takeOpenCircleId(intent)
        PendingTripOpen.take(intent)
        PendingRideOpen.take(intent)
        PendingUpdateOpen.take(intent)
        PendingMapOpen.take(intent)
        PendingConvoyInvite.take(intent)
    }

    /**
     * onStart, not onResume. Returning from the install sheet, the unknown-
     * sources settings screen or a browser all fire onResume, and re-entering
     * the check on the way back from the thing the check just started is how a
     * state machine chases its own tail. The hourly throttle would mask it.
     */
    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { UpdateChecker.automaticCheck(this@MainActivity) }
    }

    /** onResume, not onStart: coming back from the system's permission screen
     *  or a permission dialog resumes the activity without stopping it. The
     *  same holds for a Custom Tab that does not cover the whole task. */
    override fun onResume() {
        super.onResume()
        PermissionEvents.recordIfChanged(this)
        // After onNewIntent, so a sign-in redirect has already been taken;
        // still waiting here means the login tab was closed without one.
        PendingSignIn.returnedFromBrowser()
    }

    /**
     * Spends the authorization code from a `detour://auth/callback` redirect.
     *
     * On the activity's own scope rather than a screen's: the redirect can land
     * while the Friends screen is not composed (the browser was in front), and
     * the exchange has to happen once, not once per recomposition. The outcome
     * goes to [PendingSignIn], which is what the screen reads.
     */
    private fun takeSignInRedirect(intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        if (!Oidc.isCallback(data)) return
        PendingSignIn.begin()
        lifecycleScope.launch {
            try {
                Oidc.complete(data)
                // Read after complete(), never before: the handle is decoded out
                // of the access token by Auth.store(), so it does not exist until
                // the exchange has happened.
                PendingSignIn.succeed(Auth.username.value)
                // Now that there is a session, register this install for push.
                Push.refresh(this@MainActivity)
                // And ask again for the flags: the start-up answer was the
                // signed-out defaults, without this account's overrides.
                FeatureFlags.refreshQuietly()
            } catch (e: Exception) {
                // Oidc.complete's own AuthExceptions carry a sentence written
                // for the rider; anything else (network, token endpoint) is
                // raw text and goes through failureText. Not failureText for
                // both: it reads an AuthException as an expired session.
                val reason = (e as? AuthException)?.message ?: failureText("Sign-in", e)
                // A failed sign-in leaves no other trace: there is no crash, the
                // browser has closed, and the screen it used to report to may not
                // be composed (see PendingSignIn). Logged so `adb logcat -s
                // DetourAuth` answers "why" without a rebuild — ASVS 5.0.0
                // V16.3.2 asks for failed authorization attempts to be logged.
                //
                // `reason` and the throwable, never `data`: the redirect URI is
                // the one string here that carries the authorization code, and
                // logging a credential is what V16.2.5 forbids. Oidc.complete's
                // messages are written to be safe to print for the same reason.
                Log.w(TAG, "sign-in redirect did not become a session: $reason", e)
                PendingSignIn.fail(reason)
            }
        }
    }
}

private const val TAG = "DetourAuth"

/**
 * Keeps the display awake for as long as the caller is composed (#703). A map
 * app is glanced at while driving, so the map entry holds this - and only the
 * map: it used to be FLAG_KEEP_SCREEN_ON on the whole window, which kept
 * History, Settings and every other screen awake too. The flag is the view's, so
 * it also lapses while the app is in the background.
 */
@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/**
 * Asks the system to run the window at [hz] for as long as the caller is
 * composed (#901). The map follows the rider with MapLibre and four
 * `withFrameNanos` loops that otherwise run at the panel's rate - 120 Hz on a
 * high-refresh phone - for eases that look the same at 60. Scoped to the map
 * entry like [KeepScreenOn], so History, Settings and the rest keep the panel
 * rate, and the previous preference comes back on dispose. A request, not a
 * cap: the system may still pick another rate, and a 60 Hz panel sees no change.
 */
@Composable
private fun PreferRefreshRate(hz: Float) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, hz) {
        val previous = window.attributes.preferredRefreshRate
        window.attributes = window.attributes.apply { preferredRefreshRate = hz }
        onDispose {
            window.attributes = window.attributes.apply { preferredRefreshRate = previous }
        }
    }
}

/** What the map entry asks for through [PreferRefreshRate] (#892 owner decision 1A). */
private const val MAP_REFRESH_RATE_HZ = 60f

@Composable
private fun rememberProjecting(): Boolean {
    val ctx = LocalContext.current
    var projecting by remember { mutableStateOf(false) }
    DisposableEffect(ctx) {
        val live = CarConnection(ctx).type
        val obs = Observer<Int> { projecting = it == CarConnection.CONNECTION_TYPE_PROJECTION }
        live.observeForever(obs)
        onDispose { live.removeObserver(obs) }
    }
    return projecting
}

/**
 * [phoneDrivingLocked] for this activity. Permissions and the explainer's
 * Continue are not observable, so they are re-read on every lifecycle change:
 * the system permission dialog and app settings both resume the activity on
 * the way back, which is when a grant shows up and the lock returns.
 */
@Composable
private fun rememberPhoneDrivingLocked(): Boolean {
    val ctx = LocalContext.current
    val projecting = rememberProjecting()
    val signInBusy by PendingSignIn.busy.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val startup = remember(ctx, lifecycle, projecting) { currentStartupAsk(ctx) }
    return phoneDrivingLocked(projecting, startup, signInBusy)
}

/** Covers [AppRoot] while projecting: an opaque Surface takes every touch, and Back goes nowhere. */
@Composable
private fun PhoneDrivingLock() {
    BackHandler {}
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.padding(32.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.phone_driving_lock), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun AppRoot() {
    // Created here, above the navigation swap, so it outlives MapScreen's
    // composition — that is the whole point of it. AppRoot is composed for the
    // Activity's life, which is the correct scope for a MapView's Context. See
    // RetainedMap.
    val themePref by Settings.theme.collectAsStateWithLifecycle()
    val retainedMap = rememberRetainedMap(darkTheme = isAppDarkTheme(themePref))

    // App-scoped, for the news that is not any one screen's: a sign-in that
    // failed behind the browser, a sync that could not reach the server. Those
    // used to announce themselves from MapScreen, which only worked because a
    // cold start happens to land there. MapScreen keeps a host of its own for
    // spin errors, which genuinely are the map's.
    val appSnackbar = remember { SnackbarHostState() }
    val appScope = rememberCoroutineScope()
    // What screens reach through LocalAppMessages (§5.4): this host, on this scope,
    // so a notice fired as its screen pops still shows.
    val appMessages = rememberAppMessages(appSnackbar, appScope)

    // Wrapped, not bare: ensureLoaded() is not suspend and reads JSON off
    // disk, so the off-main-thread guarantee rests entirely on the caller —
    // see PlacesPresenter's KDoc. Bare inside MapScreen, where this used to
    // live, it ran on the main thread during the first frame of the app's
    // start destination, which is the one frame a cold start cannot spare.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { SavedPlaces.ensureLoaded() }
    }

    // A sign-in that fails on the way back from the browser had exactly one
    // reader — FriendsScreen, the screen with the button on it — and `screen` in
    // AppRoot is a plain `remember`. So whenever Android restarted the app behind
    // the browser, the redirect landed on a fresh process that composes the map,
    // and the reason went nowhere at all. That is the case most likely to fail,
    // which made it the case least likely to be explained.
    //
    // Its own effect rather than a write into `error` above: that var has a dozen
    // writers already, and a sign-in failure is not a spin failure. Repeats are
    // not a concern here — every Sign in tap clears this first, so a second
    // identical failure still re-keys from null.
    val signInError by PendingSignIn.error.collectAsStateWithLifecycle()
    LaunchedEffect(signInError) {
        signInError?.let { appSnackbar.showSnackbar(it) }
    }
    // And the same for a sign-in that worked, which said even less: the avatar in
    // the top corner turned from a question mark into a letter, and that was the
    // whole announcement. Cleared once shown so returning to the map later does
    // not re-announce it — the failure above needs no such call, because every
    // Sign in tap clears it on the way out.
    val signedInAs by PendingSignIn.signedInAs.collectAsStateWithLifecycle()
    LaunchedEffect(signedInAs) {
        val handle = signedInAs ?: return@LaunchedEffect
        appSnackbar.showSnackbar(
            if (handle.isBlank()) "Signed in" else "Signed in as $handle"
        )
        PendingSignIn.clearSignedIn()
    }

    // What changed in the version just installed in-app, once (#359). Marked
    // seen on dismiss, not on show: every route back after a self-update is a
    // cold start, so a rider who never saw it gets it next time.
    var installedNotes by remember { mutableStateOf(InstalledNotes.unseen()) }
    installedNotes?.let { notes ->
        InstalledNotesDialog(notes) {
            InstalledNotes.markSeen()
            installedNotes = null
        }
    }

    // The back stack the app owns, rooted at the map. This replaced `screen` — a
    // single value that could not say which way the rider moved, because
    // SETTINGS -> HUB and HUB -> SETTINGS are the same pair of values in the
    // opposite order. A list knows: it either grew or it shrank.
    //
    // rememberNavBackStack, not remember: the stack goes into saved state, so it
    // survives a rotation and a process death. `screen` was a plain `remember`,
    // which is why a rotation anywhere in the app used to return the rider to the
    // Pull from the sync server on launch: restores everything after a
    // reinstall and picks up trips recorded while the app was closed. Gated
    // by SyncClient.syncIfDue() so relaunching soon after a sync (the common
    // case) doesn't re-pay the full-history round trip every time.
    LaunchedEffect(Unit) {
        if (SyncClient.configured() && Account.signedIn) {
            withContext(Dispatchers.IO) {
                try {
                    // Only after a sync that ran: on a reinstall that is
                    // what restores the traces the backfill reads.
                    if (SyncClient.syncIfDue() != null) runBackfillQuietly()
                } catch (e: Exception) {
                    // offline, server down, or signed out; next launch catches up
                }
            }
        }
    }

    // map.
    val backStack = rememberNavBackStack(Destination.Map)

    // The after-crash offer and the crash-report notice (#824), after the
    // release notes rather than stacked on top of them.
    CrashPrompts(
        held = installedNotes != null,
        onReviewCrash = { backStack.push(Destination.SettingsProblemReport(withCrash = true)) },
    )

    // A tapped arrival/departure notification opens straight to that circle,
    // wherever the app was.
    //
    // Replaces the stack rather than pushing, and that preserves today's
    // behaviour rather than changing it: with a single `screen` value, back from
    // Circles ran the `else -> Screen.HUB` branch regardless of where the rider
    // had been, so the implicit chain was already Map -> Hub -> Circles. A bare
    // push would be the change, sending back to whatever the notification
    // interrupted.
    val openCircleId by PendingCircleOpen.circleId.collectAsStateWithLifecycle()
    LaunchedEffect(openCircleId) {
        val id = openCircleId ?: return@LaunchedEffect
        // Lands on the circle itself now that CircleDetail is a destination,
        // where before it could only reach the Circles screen and hand it the id
        // to select. Back walks Circles -> Hub -> Map, the chain the old
        // `else -> Screen.HUB` branch produced implicitly.
        backStack.resetTo(circleNotificationStack(id))
        // Clearing is what lets a second tap navigate again. CirclesScreen used
        // to do this once it had consumed the id; the destination carries it now.
        PendingCircleOpen.clear()
    }

    // A tapped trip-ended notification opens that trip, not just the app.
    val openTripStartMs by PendingTripOpen.startTimeMs.collectAsStateWithLifecycle()
    LaunchedEffect(openTripStartMs) {
        val start = openTripStartMs ?: return@LaunchedEffect
        // load() reads and parses a file, so it stays off the main thread — same
        // reasoning as HistoryScreen's own load. Existence is settled here rather
        // than inside the TripDetail entry because a trip that is gone must not
        // land on a blank detail screen: deleted, or dropped by a /sync merge
        // before the tap, and the history list is the honest fallback. Same
        // choice the old effect made.
        val exists = withContext(Dispatchers.IO) {
            TripStore.load().any { it.startTimeMs == start }
        }
        backStack.resetTo(tripNotificationStack(if (exists) start else null))
        // Clearing is what lets a second tap navigate again.
        PendingTripOpen.clear()
    }

    // A tapped planned-ride reminder opens that ride.
    val openRideId by PendingRideOpen.rideId.collectAsStateWithLifecycle()
    LaunchedEffect(openRideId) {
        val id = openRideId ?: return@LaunchedEffect
        backStack.resetTo(plannedRideNotificationStack(id))
        // Clearing is what lets a second tap navigate again.
        PendingRideOpen.clear()
    }

    // A tapped update notification opens the Settings row that can install it.
    val openUpdateSettings by PendingUpdateOpen.open.collectAsStateWithLifecycle()
    LaunchedEffect(openUpdateSettings) {
        if (!openUpdateSettings) return@LaunchedEffect
        backStack.resetTo(updateNotificationStack())
        // Clearing is what lets a second tap navigate again.
        PendingUpdateOpen.clear()
    }

    // A tapped convoy alert (#906) opens the map, where the pills and banner are.
    MapOpener(backStack)

    // A tapped convoy invite link (#764) opens the join confirm screen.
    ConvoyInviteOpener(backStack)

    // Sub-screens slide in over the map from the right and slide back out the
    // same way, so opening and closing feel like a push and a pop.
    //
    // Which of the two it is no longer comes from a depth table. NavDisplay takes
    // the two specs separately because it knows whether the list grew or shrank,
    // and predictivePopTransitionSpec drives the system back gesture, which this
    // app did not animate at all before — the manifest has carried
    // android:enableOnBackInvokedCallback="true" since before this change
    // (AndroidManifest.xml:50), so the gesture was opted into with nothing
    // drawing it.
    //
    // The two animation bodies are the ones ui/PushPopContent shipped before it
    // was deleted, moved verbatim. Only the choice between them changed hands.
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalAppMessages provides appMessages) {
            NavDisplay(
                backStack = backStack,
                onBack = { backStack.pop() },
                transitionSpec = {
                    (slideInHorizontally { it } + fadeIn()) togetherWith
                        (slideOutHorizontally { -it / 4 } + fadeOut())
                },
                popTransitionSpec = {
                    // What we are returning to eases in from the left while the screen
                    // being left slides off to the right, the way it came in.
                    (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally { it } + fadeOut())
                },
                predictivePopTransitionSpec = {
                    (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally { it } + fadeOut())
                },
                entryProvider = entryProvider {
                    entry<Destination.Map> {
                        KeepScreenOn()
                        PreferRefreshRate(MAP_REFRESH_RATE_HZ)
                        MapScreen(
                            onOpenHub = { backStack.push(Destination.Hub) },
                            // The home sheet's two cards, and the only way to Routes and
                            // Friends: You no longer repeats them (#1024). Social opens
                            // Friends directly, which carries the Circles row.
                            onOpenRoutes = { backStack.push(Destination.Routes) },
                            onOpenSocial = { backStack.push(Destination.Friends) },
                            retained = retainedMap,
                        )
                    }
                    entry<Destination.Hub> {
                        HubScreen(
                            onBack = { backStack.pop() },
                            onOpenProfile = { backStack.push(Destination.Profile) },
                            onOpenSettings = { backStack.push(Destination.Settings) },
                            onOpenHistory = { backStack.push(Destination.History) },
                            onOpenSavedPlaces = { backStack.push(Destination.SavedPlaces) },
                            onOpenBadges = { backStack.push(Destination.Badges) },
                        )
                    }
                    entry<Destination.History> {
                        HistoryScreen(
                            onBack = { backStack.pop() },
                            onOpenTrip = { trip ->
                                backStack.push(Destination.TripDetail(trip.startTimeMs))
                            },
                        )
                    }
                    entry<Destination.TripDetail> { key ->
                        TripDetailEntry(
                            startTimeMs = key.startTimeMs,
                            onBack = { backStack.pop() },
                            onOpenRoute = { id -> backStack.push(Destination.RouteEditor(id)) },
                        )
                    }
                    entry<Destination.Badges> {
                        BadgesScreen(
                            onBack = { backStack.pop() },
                            onOpenCoverageMap = { backStack.push(Destination.CoverageMap) },
                        )
                    }
                    entry<Destination.CoverageMap> {
                        CoverageMapScreen(onBack = { backStack.pop() })
                    }
                    entry<Destination.Profile> {
                        ProfileScreen(
                            onBack = { backStack.pop() },
                            onSignedOut = { backStack.returnToMap() },
                        )
                    }
                    entry<Destination.Friends> {
                        FriendsScreen(
                            onBack = { backStack.pop() },
                            onOpenServerSettings = { backStack.push(Destination.SettingsServersSync) },
                            onOpenCircles = { backStack.push(Destination.Circles) },
                        )
                    }
                    entry<Destination.Circles> {
                        CirclesScreen(
                            onBack = { backStack.pop() },
                            onOpenCircle = { id -> backStack.push(Destination.CircleDetail(id)) },
                        )
                    }
                    entry<Destination.CircleDetail> { key ->
                        CircleDetailScreen(
                            circleId = key.circleId,
                            onBack = { backStack.pop() },
                            // #294: go from a name to their position on the map.
                            // Circles is up to three pushes deep, so this leaves
                            // everything and returns to the map the way
                            // RoutesScreen's onNavigate already does, rather than
                            // popping once.
                            onFocusRider = { riderId, displayName ->
                                RiderFocusHolder.request(riderId, displayName)
                                backStack.returnToMap()
                            },
                        )
                    }
                    entry<Destination.Settings> {
                        SettingsScreen(
                            onBack = { backStack.pop() },
                            onOpenSpoke = { spoke -> backStack.push(spoke) },
                        )
                    }
                    // One entry per spoke rather than one, because entryProvider dispatches on the
                    // concrete key type — a spoke with no entry here crashes the app when its
                    // hub row is tapped (Licences did). Each renders through the same SettingsSpokeScreen,
                    // whose `when` is exhaustive over Destination.SettingsSpoke.
                    entry<Destination.SettingsAppearanceMap> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsTrackingVehicles> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsNavigation> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsFog> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsDisplaysMedia> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsServersSync> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsObd2> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsLicences> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SettingsProblemReport> { key ->
                        SettingsSpokeScreen(key, onBack = { backStack.pop() }, onNavigate = { backStack.push(it) })
                    }
                    entry<Destination.SavedPlaces> { SavedPlacesScreen(onBack = { backStack.pop() }) }
                    entry<Destination.Routes> {
                        RoutesScreen(
                            onBack = { backStack.pop() },
                            onCreateNew = { backStack.push(Destination.RouteEditor(null)) },
                            onEdit = { route -> backStack.push(Destination.RouteEditor(route.id)) },
                            // A push, not returnToMap(): riding a saved route used to
                            // clear the stack, so a rider who tapped Ride to look at a
                            // route could not get back to the list to pick another one.
                            // Pushing keeps Routes underneath, so back returns to it.
                            //
                            // Map appearing twice in the stack is legitimate and
                            // deliberate — NavActionsTest names this exact path. push()
                            // ignores a push onto the same destination, so [Map, Map] is
                            // unreachable, and NavDisplay only composes the top entry
                            // (plus the one it is animating from), so the single
                            // retained MapView is never asked for two parents at once.
                            onNavigate = { backStack.push(Destination.Map) },
                            onOpenPlannedRides = { backStack.push(Destination.PlannedRides) },
                        )
                    }
                    entry<Destination.PlannedRides> {
                        PlannedRidesScreen(
                            onBack = { backStack.pop() },
                            onOpenRide = { id -> backStack.push(Destination.PlannedRideDetail(id)) },
                            onNewRide = { backStack.push(Destination.PlannedRideEditor(null)) },
                        )
                    }
                    entry<Destination.PlannedRideDetail> { key ->
                        PlannedRideDetailScreen(
                            rideId = key.rideId,
                            onBack = { backStack.pop() },
                            onEdit = { backStack.push(Destination.PlannedRideEditor(key.rideId)) },
                            // A push, like Routes' Ride: back returns to the ride.
                            onRide = { backStack.push(Destination.Map) },
                        )
                    }
                    entry<Destination.PlannedRideEditor> { key ->
                        PlannedRideEditorScreen(
                            rideId = key.rideId,
                            onBack = { backStack.pop() },
                            onFinish = { backStack.pop() },
                        )
                    }
                    entry<Destination.RouteEditor> { key ->
                        RouteEditorEntry(
                            routeId = key.routeId,
                            onBack = { backStack.pop() },
                            onSaved = { backStack.pop() },
                        )
                    }
                },
            )
        }

        SnackbarHost(
            hostState = appSnackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
        )
    }
}

/**
 * Replaces the whole stack in one snapshot.
 *
 * Two statements — clear then addAll — would let a reader observe an empty back
 * stack, which NavDisplay has no entry to render. `withMutableSnapshot` makes the
 * pair atomic.
 */
private fun NavBackStack<NavKey>.resetTo(entries: List<Destination>) {
    Snapshot.withMutableSnapshot {
        clear()
        addAll(entries)
    }
}

/**
 * Opens the map when a tapped convoy alert (#906) asked [PendingMapOpen] to, whatever screen
 * the app was left on. Its own composable, as [ConvoyInviteOpener] is, to keep AppRoot under
 * detekt's complexity limit.
 */
@Composable
private fun MapOpener(backStack: NavBackStack<NavKey>) {
    val openMap by PendingMapOpen.open.collectAsStateWithLifecycle()
    LaunchedEffect(openMap) {
        if (!openMap) return@LaunchedEffect
        backStack.resetTo(listOf(Destination.Map))
        // Clearing is what lets a second tap navigate again.
        PendingMapOpen.clear()
    }
}

/**
 * Opens the link [PendingConvoyInvite] holds (#764): hands it to the join confirm screen and
 * goes to Friends. Behind the same flag as pasting a link; off, the app just opens. Cleared
 * last, as AppRoot's notification links are: clearing changes the key and would cancel the
 * effect before the flag read came back.
 */
@Composable
private fun ConvoyInviteOpener(backStack: NavBackStack<NavKey>) {
    val inviteLink by PendingConvoyInvite.link.collectAsStateWithLifecycle()
    LaunchedEffect(inviteLink) {
        val link = inviteLink ?: return@LaunchedEffect
        // isOn can read the flags cache from disk on the first call of a session.
        if (withContext(Dispatchers.IO) { FeatureFlags.isOn(Flag.CONVOY_JOIN_LINK) }) {
            ConvoyJoinStore.open(link)
            backStack.resetTo(convoyInviteStack())
        }
        PendingConvoyInvite.clear()
    }
}

/**
 * [TripDetailScreen] reached from a key rather than from a passed `Trip`.
 *
 * The old code held the trip in an `AppRoot` local, set on the way in from
 * History and left stale once navigated away. A key has to survive being written
 * to saved state and read back after the process died, and `Trip` has no id field
 * — trips are keyed by `startTimeMs` (`TripStore.kt`) — so the screen loads its
 * own subject.
 *
 * `TripStore.load()` reads and parses a file, so it stays off the main thread.
 * Null renders nothing, which is what `detailTrip?.let { … }` did before.
 */
@Composable
private fun TripDetailEntry(startTimeMs: Long, onBack: () -> Unit, onOpenRoute: (Long) -> Unit) {
    var trip by remember(startTimeMs) { mutableStateOf<Trip?>(null) }
    LaunchedEffect(startTimeMs) {
        trip = withContext(Dispatchers.IO) {
            TripStore.load().find { it.startTimeMs == startTimeMs }
        }
    }
    trip?.let { TripDetailScreen(trip = it, onBack = onBack, onOpenRoute = onOpenRoute) }
}

/**
 * [RouteEditorScreen] reached from a route id rather than from a passed
 * `SavedRoute?`.
 *
 * No IO here, unlike [TripDetailEntry]: `Routes.routes` is already a `StateFlow`
 * of the loaded list, so the subject is a lookup. A null [routeId] means a new
 * route, the same convention the old `editingRoute` local used.
 */
@Composable
private fun RouteEditorEntry(routeId: Long?, onBack: () -> Unit, onSaved: () -> Unit) {
    val routes by RouteStore.routes.collectAsStateWithLifecycle()
    RouteEditorScreen(
        editing = routeId?.let { id -> routes.find { it.id == id } },
        onBack = onBack,
        onSaved = onSaved,
    )
}

package com.jellemax.detour.car

import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.versioning.CarAppApiLevels
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.ExploredArea
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NoRouteException
import com.jellemax.detour.data.NoRoutingServerException
import com.jellemax.detour.data.PoiKind
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.data.RoutingClient
import com.jellemax.detour.data.RoutingServer
import com.jellemax.detour.data.ServerConfig
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.data.pickCandidate
import com.jellemax.detour.map.RouteTileCache
import com.jellemax.detour.map.startHeading
import com.jellemax.detour.tracking.TripTrackingService
import com.jellemax.detour.tracking.hasPreciseLocation
import com.jellemax.detour.ui.formatDistanceKm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToLong

private const val TAG = "DetourPreview"

/** The demo route: Bruges station to the Kruispoort side of town, about 4 km and 5 minutes. */
private val DEMO_FROM = LatLon(51.1972, 3.2170)
private val DEMO_TO = LatLon(51.2098, 3.2375)

/** How long Start on the move waits for a fresh line before using the previewed one. */
private const val FRESH_LINE_WAIT_MS = 4_000L

/**
 * The one step between any destination and guidance: search results, saved
 * places, a spin, a regroup pin and "Navigate to X" all land here, and Start
 * navigation is the way on from it.
 *
 * The rows keep their titles from one state to the next and only the text
 * under them changes. A pane whose titles change counts as a new template, and
 * the host closes an app that shows more than five in one task, which a few
 * retries would reach.
 *
 * [autoStart] skips the button once there is a route: a driver who said
 * "Navigate to X" has already asked for it.
 */
internal class RoutePreviewScreen(
    carContext: CarContext,
    private val renderer: CarMapRenderer,
    private val target: CarDestination,
    private var autoStart: Boolean = false,
) : Screen(carContext) {

    private val plan = CarRoutePlan(plan = ::fetch)
    private var attempt: Job? = null
    private var starting = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startCarLocation()
                // Posted: back from NavScreen, that screen clears the line after this runs.
                lifecycleScope.launch(Dispatchers.Main) {
                    (plan.state.value as? CarRouteState.Ready)?.let { showOnMap(it.trip) }
                }
            }

            override fun onStop(owner: LifecycleOwner) = stopCarLocation()

            // Not onStop: NavScreen draws the same route on the same map as it
            // comes up over this screen.
            override fun onDestroy(owner: LifecycleOwner) = renderer.setRoute(null, null)
        })
        lifecycleScope.launch { plan.state.collect { onState(it) } }
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                TripTrackingService.lastFix.collect { fix ->
                    if (fix == null) return@collect
                    // No limit: nothing here tracks it, and the last screen's would go stale.
                    renderer.updateHud(fix.speedMps * 3.6, limitKmh = null)
                    if (target == CarDestination.Demo) return@collect
                    val pos = LatLon(fix.lat, fix.lon)
                    renderer.follow(pos, fix.bearingDeg, fix.speedMps, zoomFrom(pos), fix.elapsedRealtimeMs)
                }
            }
        }
        if (needsPermission()) invalidate() else retry()
    }

    // ---- planning ---------------------------------------------------------

    private fun needsPermission() = target != CarDestination.Demo && !hasPreciseLocation(carContext)

    private fun retry() {
        attempt?.cancel()
        attempt = lifecycleScope.launch {
            plan.run(if (target == CarDestination.Demo) flowOf(DEMO_FROM) else carPositions(carContext))
        }
    }

    private suspend fun fetch(from: LatLon): CarTrip {
        val config = withContext(Dispatchers.IO) { RoutingServer.load() }
        return when (target) {
            is CarDestination.Place ->
                CarTrip(from, target.at, target.name, route(config, from, target.at), config)
            is CarDestination.Spin -> spin(config, from, target.radiusKm)
            CarDestination.Demo -> {
                val name = carContext.getString(R.string.car_demo_name)
                CarTrip(DEMO_FROM, DEMO_TO, name, route(config, DEMO_FROM, DEMO_TO), config)
            }
        }
    }

    /** The rider's preferences, because [NavScreen]'s reroute passes them too;
     *  [TravelMode.CAR] only, never the phone's curvy preset (#659). */
    private suspend fun route(config: ServerConfig, from: LatLon, to: LatLon): RouteResult {
        val heading = if (target == CarDestination.Demo) null else startHeading()
        return withContext(Dispatchers.IO) {
            RoutingClient.route(config, from, to, TravelMode.CAR.ghProfile, Settings.routePreferences(), heading)
        }
    }

    private suspend fun spin(config: ServerConfig, from: LatLon, radiusKm: Float): CarTrip =
        withContext(Dispatchers.IO) {
            // Said as itself: without a server the pick below fails as "no roads".
            if (!RoutingServer.routingUsable(config)) throw NoRoutingServerException()
            val picked = pickCandidate(
                config, from, radiusKm * 1000.0, 0.0,
                TravelMode.CAR, PoiKind.ROAD, bearing = null, ExploredArea.load(),
            )
            val route = picked.route ?: throw NoRouteException("The spin's destination has no route")
            CarTrip(from, picked.destination, picked.name, route, config)
        }

    private fun onState(state: CarRouteState) {
        if (state is CarRouteState.Ready) {
            // #737: cache the corridor now, before Start; most of its tiles serve the Start corridor too.
            RouteTileCache.prefetch(carContext, state.trip.route.polyline, carContext.isDarkMode)
            showOnMap(state.trip)
            if (autoStart) {
                autoStart = false
                start(state.trip, NavDrive.REAL)
            }
        } else {
            renderer.setRoute(null, null)
        }
        invalidate()
    }

    /** The whole route. A parked car may not send another fix for a while, so the map moves now. */
    private fun showOnMap(trip: CarTrip) {
        renderer.setRoute(trip.route.polyline, trip.destination)
        val fix = TripTrackingService.lastFix.value.takeIf { target != CarDestination.Demo }
        val at = fix?.let { LatLon(it.lat, it.lon) } ?: trip.from
        renderer.follow(
            at, fix?.bearingDeg, fix?.speedMps ?: 0.0, zoomFrom(at),
            fix?.elapsedRealtimeMs ?: SystemClock.elapsedRealtime(),
        )
    }

    private fun zoomFrom(pos: LatLon): Double {
        val closest = Settings.defaultZoom.value.toDouble()
        val ready = plan.state.value as? CarRouteState.Ready ?: return closest
        return overviewZoom(pos, ready.trip.route.polyline, closest)
    }

    // ---- starting ---------------------------------------------------------

    /** Guidance on [trip]; ignored while an earlier press is still on its way. */
    private fun start(trip: CarTrip, drive: NavDrive) {
        if (starting) return
        starting = true
        lifecycleScope.launch {
            try {
                val here = TripTrackingService.lastFix.value?.let { LatLon(it.lat, it.lon) }
                val stale = drive == NavDrive.REAL && needsFreshLine(trip, here, moving = startHeading() != null)
                val fresh = if (stale && here != null) freshLine(trip, here) else null
                screenManager.push(NavScreen(carContext, renderer, fresh ?: trip, drive))
            } finally {
                starting = false
            }
        }
    }

    /** [trip] routed again from [here], or null when that fails or takes too long. */
    private suspend fun freshLine(trip: CarTrip, here: LatLon): CarTrip? = try {
        withTimeoutOrNull(FRESH_LINE_WAIT_MS) { route(trip.config, here, trip.destination) }
            ?.takeIf { it.instructions.isNotEmpty() }
            ?.let { trip.copy(from = here, route = it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // inline: not a failure the driver sees; the previewed line still works.
        Log.w(TAG, "fresh start route failed, using the previewed line", e)
        null
    }

    private fun search() {
        screenManager.popToRoot()
        screenManager.push(SearchScreen(carContext, renderer))
    }

    // ---- template ---------------------------------------------------------

    override fun onGetTemplate(): Template {
        if (needsPermission()) {
            return CarLocationAccess.template(carContext, Action.BACK) {
                if (!needsPermission()) {
                    startCarLocation()
                    retry()
                }
                invalidate()
            }
        }
        val header = Header.Builder()
            .setTitle(carContext.getString(R.string.car_preview_title))
            .setStartHeaderAction(Action.BACK)
            .build()
        val content = PaneTemplate.Builder(pane()).setHeader(header)
        val strip = readyStrip()
        // Below car API 7 there is no map-backed variant; the pane is the whole
        // screen, and carries the strip itself.
        if (!hasMap()) {
            strip?.let { content.setActionStrip(it) }
            return content.build()
        }
        return MapWithContentTemplate.Builder()
            .setContentTemplate(content.build())
            .apply { strip?.let { setActionStrip(it) } }
            .build()
    }

    private fun hasMap() = carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_7

    private fun pane(): Pane {
        val pane = Pane.Builder()
        val row = Row.Builder().setTitle(rowTitle())
        when (val state = plan.state.value) {
            CarRouteState.Locating -> row.addText(carContext.getString(R.string.car_waiting_for_location))
            CarRouteState.Working -> row.addText(carContext.getString(workingText()))
            is CarRouteState.Ready -> {
                // A spin's title stays "Random road", so its name goes below it.
                if (target is CarDestination.Spin) state.trip.name?.let { row.addText(it) }
                row.addText(summary(state.trip.route))
                pane.addAction(
                    action(R.string.car_start_navigation, primary = true) {
                        start(state.trip, if (target == CarDestination.Demo) NavDrive.DEMO else NavDrive.REAL)
                    },
                )
                if (offersTestDrive() && !hasMap()) {
                    pane.addAction(action(R.string.car_test_drive) { start(state.trip, NavDrive.TEST) })
                }
            }
            is CarRouteState.Failed -> {
                row.addText(carContext.getString(problemText(state.problem)))
                failedActions(state.problem).forEach { pane.addAction(it) }
            }
        }
        return pane.addRow(row.build()).build()
    }

    /**
     * What else a ready route offers. On the map rather than in the pane: two
     * pane buttons share its width, and "Start navigation" then no longer fits
     * on a small screen. Without a map the pane has the whole screen and its
     * strip takes one titled action at most (the host library throws on two),
     * so there the test drive is a pane button.
     */
    private fun readyStrip(): ActionStrip? {
        val trip = (plan.state.value as? CarRouteState.Ready)?.trip ?: return null
        val actions = listOfNotNull(
            if (offersTestDrive() && hasMap()) {
                stripAction(R.string.car_test_drive) { start(trip, NavDrive.TEST) }
            } else {
                null
            },
            if (target is CarDestination.Spin) stripAction(R.string.car_spin_again) { retry() } else null,
        )
        if (actions.isEmpty()) return null
        return ActionStrip.Builder().apply { actions.forEach { addAction(it) } }.build()
    }

    /** The demo is a test drive already. */
    private fun offersTestDrive() = target != CarDestination.Demo

    private fun stripAction(@StringRes title: Int, onClick: () -> Unit): Action =
        Action.Builder()
            .setTitle(carContext.getString(title))
            .stayVisible(carContext)
            .setOnClickListener(onClick)
            .build()

    private fun rowTitle(): String = when (target) {
        is CarDestination.Place ->
            target.name?.takeIf { it.isNotBlank() } ?: carContext.getString(R.string.car_nav_destination)
        is CarDestination.Spin -> carContext.getString(R.string.car_spin_random_road)
        CarDestination.Demo -> carContext.getString(R.string.car_demo_name)
    }

    @StringRes
    private fun workingText(): Int =
        if (target is CarDestination.Spin) R.string.car_spin_spinning else R.string.car_preview_working

    private fun summary(route: RouteResult): String = listOfNotNull(
        route.distanceMeters?.let { formatDistanceKm(it) },
        route.timeMs?.let {
            carContext.getString(R.string.car_preview_minutes, (it / 60_000.0).roundToLong().coerceAtLeast(1))
        },
    ).joinToString(" · ")

    /** What to do next, most useful first. Two buttons share the pane's width,
     *  so where there are two their words are short. */
    private fun failedActions(problem: CarRouteProblem): List<Action> {
        val search = action(R.string.car_search) { search() }
        return when (problem) {
            CarRouteProblem.OUTSIDE_MAP -> listOf(
                action(R.string.car_demo, primary = true) {
                    screenManager.popToRoot()
                    screenManager.push(RoutePreviewScreen(carContext, renderer, CarDestination.Demo))
                },
                search,
            )
            // No server means no route here, whatever is tried again; a place
            // can still go to another app.
            CarRouteProblem.NO_SERVER ->
                listOf((target as? CarDestination.Place)?.let { handOffAction(it.at) } ?: search)
            else -> listOf(action(R.string.car_retry, primary = true) { retry() }, search)
        }
    }

    private fun handOffAction(at: LatLon): Action = action(R.string.car_other_nav_app, primary = true) {
        runCatching { CarNavIntent.handOff(carContext, at) }
            .onFailure { carContext.toast(R.string.car_handoff_no_other_app) }
    }

    private fun action(@StringRes title: Int, primary: Boolean = false, onClick: () -> Unit): Action =
        Action.Builder()
            .setTitle(carContext.getString(title))
            .apply { if (primary) setFlags(Action.FLAG_PRIMARY) }
            .setOnClickListener(onClick)
            .build()
}

/** Keeps a map strip's action on screen; the host fades the rest out after a
 *  few seconds, and hosts below car API 5 fade all of them. */
internal fun Action.Builder.stayVisible(carContext: CarContext): Action.Builder =
    if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_5) setFlags(Action.FLAG_IS_PERSISTENT) else this

@StringRes
private fun problemText(problem: CarRouteProblem): Int = when (problem) {
    CarRouteProblem.NO_LOCATION -> R.string.car_problem_no_location
    CarRouteProblem.UNREACHABLE -> R.string.car_problem_unreachable
    CarRouteProblem.NO_SERVER -> R.string.car_problem_no_server
    CarRouteProblem.OUTSIDE_MAP -> R.string.car_problem_outside_map
    CarRouteProblem.NO_ROUTE -> R.string.car_problem_no_route
    CarRouteProblem.NO_ROADS -> R.string.car_problem_no_roads
    CarRouteProblem.OTHER -> R.string.car_problem_other
}

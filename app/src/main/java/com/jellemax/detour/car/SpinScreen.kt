package com.jellemax.detour.car

import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jellemax.detour.R
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.Settings
import com.jellemax.detour.data.TravelMode
import com.jellemax.detour.drive.SpeedLimitTracker
import com.jellemax.detour.presentation.ConvoyBreakRegroupState
import com.jellemax.detour.tracking.TripTrackingService
import com.jellemax.detour.tracking.hasLocationPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "DetourSpin"

/**
 * The first car screen: the two ways to pick a destination, search and spin,
 * as rows that stay on screen. They used to sit behind an icon the host fades
 * out after a few seconds, and Google's review could not find how to start.
 * Both lead to [RoutePreviewScreen].
 *
 * Spin is road-only, [TravelMode.CAR] fixed — no POI kinds or the moto
 * round-trip loop (v1 scope, agreed with the phone-app parity question parked
 * for later). Radius has no slider widget on a car template, so its row cycles
 * through a fixed preset list instead.
 *
 * Also the free-drive map. This is the screen the head unit shows whenever
 * Detour is open and no route is running, so it draws the same following map
 * [NavScreen] does — a car app that shows a bare list while you drive reads as
 * broken next to Waze, and the split-screen panel beside a media app is drawn
 * from that same surface, so with nothing rendering into it that panel is black.
 * The rows ride along in the content pane beside the map.
 */
class SpinScreen(
    carContext: CarContext,
    private val renderer: CarMapRenderer,
) : Screen(carContext) {

    private val radiusPresetsKm = listOf(10f, 25f, 50f, 100f)
        .filter { it in TravelMode.CAR.minKm..TravelMode.CAR.maxKm }
        .ifEmpty { listOf(TravelMode.CAR.defaultKm) }
    private var radiusIndex = radiusPresetsKm.indices
        .minByOrNull { kotlin.math.abs(radiusPresetsKm[it] - TravelMode.CAR.defaultKm) } ?: 0

    // Ambient speed limit, for the HUD ring while no route is running. The
    // prefetch throttle, the snap and the three-miss clear are
    // SpeedLimitTracker's, in shared/…/drive/, shared with the phone map.
    private var limitState = SpeedLimitTracker.State()
    /** The in-flight Overpass fetch — see [updateSpeedLimit]. */
    private var limitFetchJob: Job? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startCarLocation()
                // Coming back from a drive: the last ambient sign is from
                // wherever you set off, so show nothing until the next fix
                // snaps rather than a stale limit from another town. reset()
                // keeps the prefetched area and the throttle stamp, exactly as
                // clearing these two fields by hand did.
                limitState = SpeedLimitTracker.reset(limitState)
            }

            override fun onStop(owner: LifecycleOwner) = stopCarLocation()
        })
        lifecycleScope.launch {
            // STARTED only: while NavScreen is pushed on top this screen is
            // stopped but not destroyed, and NavScreen owns the camera then.
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                TripTrackingService.lastFix.collect { fix ->
                    fix ?: return@collect
                    val pos = LatLon(fix.lat, fix.lon)
                    // No setPosition: the renderer interpolates the marker per tick
                    // from the fix `follow` receives below. See NavScreen's note.
                    renderer.follow(
                        pos, fix.bearingDeg, fix.speedMps,
                        Settings.defaultZoom.value.toDouble(),
                        fixElapsedMs = fix.elapsedRealtimeMs,
                    )
                    // Never suspends — the network side runs on its own job, see
                    // updateSpeedLimit. Still wrapped for the same reason
                    // NavScreen wraps its own fix handler: an exception out of a
                    // collector doesn't skip a frame, it takes the process down
                    // mid-drive.
                    try {
                        updateSpeedLimit(pos, fix.bearingDeg, fix.speedMps)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "speed limit snap failed", e)
                    }
                    renderer.updateHud(fix.speedMps * 3.6, limitState.limitKmh)
                }
            }
        }
        CarBreakRegroup.watch(this) { invalidate() }
    }

    override fun onGetTemplate(): Template {
        if (!hasLocationPermission(carContext)) {
            return CarLocationAccess.template(carContext, Action.APP_ICON) {
                startCarLocation()
                invalidate()
            }
        }
        val radiusKm = radiusPresetsKm[radiusIndex].toInt()
        val convoy = CarBreakRegroup.state()
        val list = ItemList.Builder()
            .addItem(row(R.string.car_home_search, R.string.car_home_search_text, R.drawable.ic_car_search) {
                screenManager.push(SearchScreen(carContext, renderer))
            })
            .addItem(row(R.string.car_home_spin, R.string.car_home_spin_text, R.drawable.ic_car_spin) {
                preview(CarDestination.Spin(radiusPresetsKm[radiusIndex]))
            })
            // The number is in the text, not the title: a list whose titles
            // change is a new template to the host, not a refresh of this one.
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_home_radius))
                    .addText(carContext.getString(R.string.car_home_radius_text, radiusKm))
                    .setOnClickListener {
                        radiusIndex = (radiusIndex + 1) % radiusPresetsKm.size
                        invalidate()
                    }
                    .build(),
            )
        CarBreakRegroup.rows(carContext, convoy).forEach { list.addItem(it) }

        val content = ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.app_name))
                    .setStartHeaderAction(Action.APP_ICON)
                    .build(),
            )
            .setSingleList(list.build())

        // The map-backed variant only exists from car API 7. On an older head
        // unit the list is still the whole screen — the strip has to go on it
        // then, whereas the wrapper owns it when there is a map behind it.
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_7) {
            convoyStrip(convoy, withRegroup = false)?.let { content.setActionStrip(it) }
            return content.build()
        }
        return MapWithContentTemplate.Builder()
            .setContentTemplate(content.build())
            .apply { convoyStrip(convoy, withRegroup = true)?.let { setActionStrip(it) } }
            .build()
    }

    private fun row(@StringRes title: Int, @StringRes text: Int, @DrawableRes icon: Int, onClick: () -> Unit): Row =
        Row.Builder()
            .setTitle(carContext.getString(title))
            .addText(carContext.getString(text))
            .setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).build(), Row.IMAGE_TYPE_ICON)
            .setOnClickListener(onClick)
            .build()

    /**
     * A navigation intent's destination: words open the search screen already
     * searching them, a point goes to its route, which starts by itself unless
     * the sender only asked to see it. Called by [DetourCarSession] with this
     * screen on top.
     */
    internal fun handleNavTarget(target: CarNavTarget) {
        when (target) {
            is CarNavTarget.Query ->
                screenManager.push(SearchScreen(carContext, renderer, initialQuery = target.text))
            is CarNavTarget.Place ->
                preview(CarDestination.Place(target.at, target.label), autoStart = target.startNow)
        }
    }

    private fun preview(destination: CarDestination, autoStart: Boolean = false) =
        screenManager.push(RoutePreviewScreen(carContext, renderer, destination, autoStart))

    /**
     * In a convoy, Break please and, with a meeting point set, Regroup (#657);
     * null outside one. A list's own strip (below car API 7) takes two actions
     * at most, so there [withRegroup] is false and the meeting point is only
     * the banner row.
     */
    private fun convoyStrip(convoy: ConvoyBreakRegroupState?, withRegroup: Boolean): ActionStrip? {
        val actions = listOfNotNull(
            CarBreakRegroup.breakAction(carContext),
            if (!withRegroup) null else CarBreakRegroup.routeAction(carContext, convoy?.regroup) { at, name ->
                preview(CarDestination.Place(at, name))
            },
        )
        if (actions.isEmpty()) return null
        return ActionStrip.Builder().apply { actions.forEach { addAction(it) } }.build()
    }

    /**
     * Posted limit for the road you're on, with no route to read it off.
     * Refreshes the prefetched set only as you near the edge of what you hold,
     * then snaps against it locally on every fix.
     *
     * The refresh runs in its own coroutine. Moving the camera before this call
     * was not enough: the fix collector is sequential, so suspending here for a
     * slow Overpass mirror conflated away every fix that landed meanwhile, and
     * the camera then had nothing new to ease towards until the request came
     * back. Same fix as [NavScreen.checkCameras].
     */
    private fun updateSpeedLimit(pos: LatLon, bearingDeg: Float?, speedMps: Double) {
        if (speedMps < SpeedLimitTracker.MIN_MPS) return
        val now = System.currentTimeMillis()
        if (SpeedLimitTracker.needsWays(limitState, pos, now) &&
            limitFetchJob?.isActive != true
        ) {
            // Throttled on failure too, and backed off after a run of them:
            // hammering the Overpass mirrors from a moving car fixes nothing and
            // gets the IP refused, which takes the sign down for hours.
            limitState = SpeedLimitTracker.fetchStarted(limitState, now)
            limitFetchJob = lifecycleScope.launch {
                // getOrNull, not getOrDefault(emptyList()): speedLimitWays now
                // returns null on a refused or unparseable answer and an empty
                // list only for an area with no tagged road. The tracker backs
                // off on the first and not on the second (SpeedLimitTracker's
                // withWays says why), and collapsing them here would give that
                // distinction away.
                val ways = runCatching {
                    withContext(Dispatchers.IO) { RoadRoulette.speedLimitWays(pos) }
                }.onFailure { Log.w(TAG, "speed limit lookup failed", it) }.getOrNull()
                limitState = SpeedLimitTracker.withWays(limitState, ways, pos)
            }
        }
        limitState = SpeedLimitTracker.onFix(limitState, pos, bearingDeg?.toDouble(), speedMps)
    }
}

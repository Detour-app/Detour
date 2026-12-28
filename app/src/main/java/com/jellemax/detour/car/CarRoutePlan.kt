package com.jellemax.detour.car

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NetworkFailureException
import com.jellemax.detour.data.NoRouteException
import com.jellemax.detour.data.NoRoutingServerException
import com.jellemax.detour.data.OutsideMapException
import com.jellemax.detour.data.RoadRoulette
import com.jellemax.detour.data.RouteResult
import com.jellemax.detour.data.ServerConfig
import com.jellemax.detour.data.SpinFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.cos
import kotlin.math.ln

// Android Auto only, with no iOS or phone caller, so it stays here rather than
// in commonMain. No Android types: the car screens have no test harness, so
// everything about starting navigation that can go wrong is decided here.

/** What a [RoutePreviewScreen] is asked to route to. */
internal sealed interface CarDestination {
    data class Place(val at: LatLon, val name: String?) : CarDestination

    /** A random road within [radiusKm]. */
    data class Spin(val radiusKm: Float) : CarDestination

    /** A fixed short route inside the default server's map, simulated only: a
     *  way to see guidance from a place that server does not cover. */
    data object Demo : CarDestination
}

/** A route that is ready to drive. */
internal data class CarTrip(
    val from: LatLon,
    val destination: LatLon,
    val name: String?,
    val route: RouteResult,
    val config: ServerConfig,
)

/** How [NavScreen] gets its positions. */
internal enum class NavDrive {
    /** GPS. */
    REAL,

    /** A simulated walk along the route, from where the car is. */
    TEST,

    /** [CarDestination.Demo]: simulated throughout, since GPS is somewhere else. */
    DEMO,
}

/** Why there is no route. Each one has its own text and next step on [RoutePreviewScreen]. */
internal enum class CarRouteProblem { NO_LOCATION, UNREACHABLE, NO_SERVER, OUTSIDE_MAP, NO_ROUTE, NO_ROADS, OTHER }

internal fun carRouteProblem(e: Throwable): CarRouteProblem = when (e) {
    is NoRoutingServerException -> CarRouteProblem.NO_SERVER
    is OutsideMapException -> CarRouteProblem.OUTSIDE_MAP
    is NoRouteException -> CarRouteProblem.NO_ROUTE
    is NetworkFailureException -> CarRouteProblem.UNREACHABLE
    is SpinFailure -> CarRouteProblem.NO_ROADS
    else -> CarRouteProblem.OTHER
}

internal sealed interface CarRouteState {
    data object Locating : CarRouteState
    data object Working : CarRouteState
    data class Ready(val trip: CarTrip) : CarRouteState
    data class Failed(val problem: CarRouteProblem) : CarRouteState
}

/**
 * From "a destination was picked" to "there is a route to start": waits for a
 * position, asks [plan] for the route, and says why when there is none.
 */
internal class CarRoutePlan(
    private val locationWaitMs: Long = LOCATION_WAIT_MS,
    private val answerWaitMs: Long = ANSWER_WAIT_MS,
    private val plan: suspend (from: LatLon) -> CarTrip,
) {
    private val _state = MutableStateFlow<CarRouteState>(CarRouteState.Locating)
    val state: StateFlow<CarRouteState> = _state.asStateFlow()

    /**
     * One attempt; call again to retry. With no position after
     * [locationWaitMs] it says so but keeps waiting, so the route still comes
     * up by itself once there is one.
     */
    suspend fun run(positions: Flow<LatLon>) {
        _state.value = CarRouteState.Locating
        val from = withTimeoutOrNull(locationWaitMs) { positions.first() } ?: run {
            _state.value = CarRouteState.Failed(CarRouteProblem.NO_LOCATION)
            positions.first()
        }
        _state.value = CarRouteState.Working
        _state.value = try {
            val trip = withTimeoutOrNull(answerWaitMs) { plan(from) }
            when {
                trip == null -> CarRouteState.Failed(CarRouteProblem.UNREACHABLE)
                // A line without instructions cannot guide anyone.
                trip.route.instructions.isEmpty() -> CarRouteState.Failed(CarRouteProblem.NO_ROUTE)
                else -> CarRouteState.Ready(trip)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CarRouteState.Failed(carRouteProblem(e))
        }
    }

    companion object {
        const val LOCATION_WAIT_MS = 10_000L

        /** Shorter than the requests' own timeouts, which can add up to a
         *  minute: Android Auto's quality rules want an answer within ten seconds. */
        const val ANSWER_WAIT_MS = 9_000L
    }
}

/** How far the car may have moved since the preview before Start asks for a new line. */
private const val STALE_START_METERS = 50.0

/**
 * Whether Start has to fetch the line again: only on the move, where a line
 * drawn from an earlier spot can open with a turn-around (#719). Standing
 * still, the previewed line is right and guidance starts at once.
 */
internal fun needsFreshLine(trip: CarTrip, now: LatLon?, moving: Boolean): Boolean =
    moving || (now != null && RoadRoulette.distanceMeters(trip.from, now) > STALE_START_METERS)

/** Dp from the centre of the map to its nearest edge, less a margin for the content card. */
private const val OVERVIEW_RADIUS_DP = 110.0

/** Metres per dp at zoom 0 on the equator, for MapLibre's 512-unit world. */
private const val METERS_PER_DP_ZOOM_0 = 78_271.5

private const val MIN_OVERVIEW_ZOOM = 5.0

/** The zoom that shows all of [line] on a map centred on [center], no closer than [closest]. */
internal fun overviewZoom(center: LatLon, line: List<LatLon>, closest: Double): Double {
    val reach = line.maxOfOrNull { RoadRoulette.distanceMeters(center, it) } ?: return closest
    if (reach <= 0.0 || closest <= MIN_OVERVIEW_ZOOM) return closest
    val metersPerDp = METERS_PER_DP_ZOOM_0 * cos(Math.toRadians(center.lat))
    return (ln(metersPerDp * OVERVIEW_RADIUS_DP / reach) / ln(2.0)).coerceIn(MIN_OVERVIEW_ZOOM, closest)
}

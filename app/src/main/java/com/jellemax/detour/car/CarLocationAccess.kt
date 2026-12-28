package com.jellemax.detour.car

import android.Manifest
import android.util.Log
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Template
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.jellemax.detour.R
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.tracking.MapSurface
import com.jellemax.detour.tracking.TripTrackingService
import com.jellemax.detour.tracking.hasLocationPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

private const val TAG = "CarLocationAccess"

/** Shows [text] on the car screen; a host that refuses it costs only the toast. */
internal fun CarContext.toast(text: Int) {
    runCatching { getCarService(AppManager::class.java).showToast(getString(text), CarToast.LENGTH_LONG) }
        .onFailure { Log.w(TAG, "toast failed", it) }
}

/**
 * Navigation-grade fixes while this screen is up; call from onStart.
 *
 * Without the visible flag the tracker sits in its batched idle mode and the
 * map crawls a step a minute. Posted, because the screen being replaced is
 * stopped after the new one starts, and its [stopCarLocation] would win. Caught,
 * because a foreground service started from a locked phone in a cradle throws,
 * and losing the map is better than losing the app mid-drive.
 */
internal fun Screen.startCarLocation() {
    if (!hasLocationPermission(carContext)) return
    lifecycleScope.launch(Dispatchers.Main) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
        runCatching {
            TripTrackingService.startMonitoring(carContext)
            TripTrackingService.setUiVisible(carContext, MapSurface.CAR, true)
        }.onFailure { Log.w(TAG, "could not start location updates", it) }
    }
}

/** The other half of [startCarLocation], from onStop. */
internal fun Screen.stopCarLocation() {
    runCatching { TripTrackingService.setUiVisible(carContext, MapSurface.CAR, false) }
}

/** Positions as they come: the last known one at once if there is any, then the tracker's fixes. */
internal fun carPositions(carContext: CarContext): Flow<LatLon> = merge(
    TripTrackingService.lastFix.filterNotNull().map { LatLon(it.lat, it.lon) },
    flow {
        if (!hasLocationPermission(carContext)) return@flow
        try {
            LocationServices.getFusedLocationProviderClient(carContext).lastLocation.await()
                ?.let { emit(LatLon(it.latitude, it.longitude)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "last location failed", e)
        }
    },
)

/**
 * The car's "location needed" screen, for every screen that needs a position.
 *
 * The grant starts here rather than by sending the driver to the phone app,
 * which Google's Android Auto review rejected: Allow is parked-only, and the
 * system dialog then shows on the phone. On a locked phone that dialog waits
 * behind the lock screen, so the text says to unlock it first and stays up;
 * a toast alone was gone before anyone had the phone in hand.
 */
internal object CarLocationAccess {

    fun template(carContext: CarContext, headerAction: Action, onResult: () -> Unit): Template =
        MessageTemplate.Builder(carContext.getString(R.string.car_spin_location_needed_text))
            .setTitle(carContext.getString(R.string.car_spin_location_needed_title))
            .setHeaderAction(headerAction)
            .addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.car_spin_location_allow))
                    .setFlags(Action.FLAG_PRIMARY)
                    .setOnClickListener(ParkedOnlyOnClickListener.create { request(carContext, onResult) })
                    .build(),
            )
            .build()

    private fun request(carContext: CarContext, onResult: () -> Unit) {
        runCatching {
            carContext.requestPermissions(
                listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            ) { granted, _ ->
                // Android stops asking after two refusals and answers at once,
                // so the way on is the phone's settings. Guidance needs the
                // precise half; approximate alone counts as not granted.
                if (Manifest.permission.ACCESS_FINE_LOCATION !in granted) {
                    carContext.toast(R.string.car_spin_location_denied)
                }
                onResult()
            }
            carContext.toast(R.string.car_spin_location_check_phone)
        }.onFailure { Log.w(TAG, "location permission request failed", it) }
    }
}

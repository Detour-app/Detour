package com.jellemax.detour.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.jellemax.detour.R
import com.jellemax.detour.data.GeocodeResult
import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.NetworkFailureException
import com.jellemax.detour.data.RecentSearchStore
import com.jellemax.detour.data.SavedPlaces
import com.jellemax.detour.presentation.SearchSession
import com.jellemax.detour.tracking.TripTrackingService
import com.jellemax.detour.tracking.hasLocationPermission
import com.jellemax.detour.ui.androidSearchSession
import com.jellemax.detour.ui.labelRes
import com.jellemax.detour.ui.searchResultDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pick a destination by name from the car screen. Same Photon backend as the
 * phone's search, and the same [RecentSearchStore] — so a place searched on the
 * phone is one tap away here, which matters when typing on a head unit is the
 * slowest thing in the car. The search itself is the phone's too: the shared
 * [SearchSession] (#1005), so its floor, debounce, bias and recents merge
 * match the map's search island.
 *
 * A pick opens [RoutePreviewScreen], which owns the route and everything that
 * can go wrong with it.
 */
class SearchScreen(
    carContext: CarContext,
    private val renderer: CarMapRenderer,
    /** What a navigation intent asked for, searched on arrival. */
    initialQuery: String = "",
) : Screen(carContext) {

    private val session = androidSearchSession()
    private val queries = MutableStateFlow(initialQuery)
    private var query = initialQuery
    /** Answers [queries] through [session]; replaced to ask the same query again. */
    private var answering: Job? = null

    init {
        // Created once per screen: the session answers every keystroke until the screen goes.
        answer()
        lifecycleScope.launch { session.state.collect { invalidate() } }
        // Same bias source as the phone's search: the tracker's last accurate fix.
        lifecycleScope.launch {
            TripTrackingService.lastFix.collect { fix ->
                fix ?: return@collect
                session.onFix(LatLon(fix.lat, fix.lon), fix.accuracyMeters)
            }
        }
        // Saved places above recents, as on the phone (#1007). The car can start without
        // MainActivity ever running, so this screen loads the store itself.
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { SavedPlaces.ensureLoaded() }
            SavedPlaces.places.collect { session.setSavedPlaces(it) }
        }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                fetchLocation()
                lifecycleScope.launch {
                    session.setRecents(withContext(Dispatchers.IO) { RecentSearchStore.load() })
                }
            }
        })
    }

    override fun onGetTemplate(): Template {
        val builder = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) = onQuery(searchText)
            override fun onSearchSubmitted(searchText: String) = onQuery(searchText)
        })
            .setHeaderAction(Action.BACK)
            .setSearchHint(carContext.getString(R.string.car_search_hint))
            .setShowKeyboardByDefault(false)
            // Every invalidate() rebuilds the template, and one built without the
            // typed text comes back with an empty field (#1087).
            .setInitialSearchText(query)

        val search = session.state.value
        // Not while a lookup is in flight: swapping to the loading template and back
        // closed the car keyboard mid-word (#1087). The list keeps the local matches
        // the session already holds until the live hits replace them.
        val list = ItemList.Builder()
        when {
            // Suggestions (saved places, then recents), not results: the session answers a
            // cleared query a moment after the host reports it, and results would hold the
            // old hits till then.
            query.isBlank() -> {
                list.setNoItemsMessage(carContext.getString(R.string.car_search_empty))
                search.suggestions.forEach { list.addItem(resultRow(it, search.near)) }
            }
            search.failure != null -> list.addItem(retryRow(search.failure!!))
            else -> {
                if (search.noResults) list.setNoItemsMessage(carContext.getString(R.string.car_search_nothing_found))
                search.results.forEach { list.addItem(resultRow(it, search.near)) }
            }
        }
        return builder.setItemList(list.build()).build()
    }

    /** A hit as the phone lists it, kind, second line and distance as the row's text (#1006). */
    private fun resultRow(result: GeocodeResult, near: LatLon?): Row =
        Row.Builder()
            .setTitle(result.name)
            .addText(searchResultDetail(result, carContext.getString(result.kind.labelRes()), near))
            .setOnClickListener { preview(result) }
            .build()

    /** A failed lookup as a row to tap, since a plain message has no way on. */
    private fun retryRow(failure: Throwable): Row {
        val offline = failure is NetworkFailureException
        val why = if (offline) R.string.car_problem_unreachable else R.string.car_search_failed
        return Row.Builder()
            .setTitle(carContext.getString(R.string.car_retry))
            .addText(carContext.getString(why))
            .setOnClickListener { answer() }
            .build()
    }

    /** Starts answering what is typed; a second call asks the current query again. */
    private fun answer() {
        answering?.cancel()
        answering = lifecycleScope.launch { session.run(queries) }
    }

    private fun onQuery(text: String) {
        query = text
        queries.value = text
        invalidate()
    }

    private fun preview(result: GeocodeResult) {
        if (!session.state.value.isSaved(result)) {
            lifecycleScope.launch(Dispatchers.IO) { RecentSearchStore.save(result) }
        }
        screenManager.push(
            RoutePreviewScreen(carContext, renderer, CarDestination.Place(result.location, result.name)),
        )
    }

    /** The last known position, so the first results are ranked from here. */
    private fun fetchLocation() {
        if (!hasLocationPermission(carContext)) return
        LocationServices.getFusedLocationProviderClient(carContext).lastLocation
            .addOnSuccessListener { loc ->
                if (loc != null) session.onFix(LatLon(loc.latitude, loc.longitude), loc.accuracy)
            }
    }
}

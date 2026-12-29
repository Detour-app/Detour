package com.jellemax.detour.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Asks `/me` who the rider is, and settles the answer only into the session
 * that asked (#1313).
 *
 * The request can outlive its session. An id written after a sign-out is
 * persisted and then stops the next rider's own resolve, and a failure recorded
 * after one stops it until the app restarts. So an answer that finds [epoch]
 * moved is dropped, success or not. [signedIn] is checked as well because
 * [Auth.clear] bumps the epoch just before it blanks the tokens: a request
 * started between the two holds the new epoch and the old rider's token.
 *
 * If another session has begun by then, this asks again on its behalf: that
 * session's own resolve was skipped by [SingleFlight] while this one was out.
 *
 * Takes lambdas for the reason [retryingRefusedAuth] does: neither [Settings]
 * nor the network can run in this module's tests.
 */
internal suspend fun resolveRiderIdForSession(
    epoch: () -> Int,
    signedIn: () -> Boolean,
    fetch: suspend () -> String,
    /** Called at most once, with a blank id when `/me` gave none. */
    settle: (id: String) -> Unit,
) {
    var settled = false
    while (!settled && signedIn()) {
        val startedEpoch = epoch()
        val id = runCatching { fetch() }.getOrDefault("")
        // A cancelled caller says nothing about `/me`; the next call asks again.
        currentCoroutineContext().ensureActive()
        if (signedIn() && epoch() == startedEpoch) {
            settle(id)
            settled = true
        }
    }
}

package com.jellemax.detour.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Unstructured on purpose, and only barely: the callers are a Switch's
 * onCheckedChange and a trip ending in a Service — neither has a scope whose
 * lifetime should decide whether a sync completes. A SupervisorJob keeps one
 * failed sync from poisoning the next.
 */
private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Fire-and-forget sync; never throws.
 *
 * This lived inside SyncClient as a bare `Thread { … }` before the core moved
 * to commonMain. It stays behind on the Android side rather than being ported
 * because it is a threading convenience, not logic: iOS callers await
 * `SyncClient.sync()` from a Task and there is nothing to share.
 */
fun SyncClient.syncQuietly() {
    if (!configured() || !Account.signedIn) return
    syncScope.launch {
        try {
            sync()
            backfillThenResync()
        } catch (e: Exception) {
            // Offline, server down, or signed out; the next sync catches up.
        }
    }
}

/**
 * Fire-and-forget [MunicipalityBackfill] pass, for a sync that ran somewhere
 * other than [syncQuietly] — the launch sync in MainActivity. In [syncScope]
 * rather than the caller's, so a rotation doesn't cancel a pass of ~80
 * lookups. Never throws.
 */
fun runBackfillQuietly() {
    syncScope.launch {
        try {
            backfillThenResync()
        } catch (e: Exception) {
            // The boundary file write failed; the next sync's trigger retries.
        }
    }
}

/** The sync that triggered the pass already uploaded the old municipality
 *  count, so a pass that grew it syncs once more. That sync's own pass is a
 *  no-op: the marker now matches. */
private suspend fun backfillThenResync() {
    if (MunicipalityBackfill.run()) SyncClient.syncQuietly()
}

package com.jellemax.detour.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which session a `/me` answer may write to (#1313): only the one that asked.
 *
 * [resolveRiderIdForSession] takes its reads and writes as parameters because
 * neither `Settings` nor the network is available in this source set, the same
 * reason [AuthRetryTest] gives.
 */
class RiderIdResolveTest {

    /** The parts of `Auth` the resolve touches; [settled] records every write, "" for a failure. */
    private class Session {
        var epoch = 1
        var signedIn = true
        val settled = mutableListOf<String>()

        fun signOut() {
            epoch++
            signedIn = false
        }

        fun signIn() {
            epoch++
            signedIn = true
        }

        suspend fun resolve(fetch: suspend () -> String) =
            resolveRiderIdForSession({ epoch }, { signedIn }, fetch) { settled += it }
    }

    @Test
    fun anAnswerForTheSessionThatAskedIsSettledOnce() = runBlocking {
        val session = Session()
        session.resolve { "rider-a" }
        assertEquals(listOf("rider-a"), session.settled)
    }

    @Test
    fun aFailureInTheSessionThatAskedIsSettledAsBlank() = runBlocking {
        val session = Session()
        session.resolve { error("unreachable") }
        assertEquals(listOf(""), session.settled)
    }

    @Test
    fun anAnswerLandingAfterSignOutIsDropped() = runBlocking {
        val session = Session()
        session.resolve {
            session.signOut()
            "rider-a"
        }
        assertEquals(emptyList(), session.settled, "the departed rider's id was written after sign-out")
    }

    @Test
    fun aFailureLandingAfterSignOutIsDropped() = runBlocking {
        val session = Session()
        session.resolve {
            session.signOut()
            error("connection reset")
        }
        assertEquals(emptyList(), session.settled, "the next session would not resolve its id until a restart")
    }

    @Test
    fun anAnswerIsDroppedWhenItAskedBetweenTheEpochBumpAndTheTokenBeingBlanked() = runBlocking {
        // Auth.clear bumps the epoch first, so the epoch alone reads as current here.
        val session = Session()
        session.resolve {
            session.signedIn = false
            "rider-a"
        }
        assertEquals(emptyList(), session.settled, "an id was written with nobody signed in")
    }

    @Test
    fun aSessionStartedWhileTheOldAnswerWasInFlightGetsItsOwnId() = runBlocking {
        // SingleFlight skipped the new session's own resolve, so this one has to do it.
        val session = Session()
        var fetches = 0
        session.resolve {
            if (++fetches == 1) {
                session.signOut()
                session.signIn()
                "rider-a"
            } else {
                "rider-b"
            }
        }
        assertEquals(listOf("rider-b"), session.settled, "the new session did not end up with its own id")
    }

    @Test
    fun aCancelledResolveIsNotSettledAsAFailure() = runBlocking {
        // Otherwise a caller cancelled after a new sign-in marks that session as failed.
        val session = Session()
        val asked = CompletableDeferred<Unit>()
        val caller = launch(start = CoroutineStart.UNDISPATCHED) {
            session.resolve {
                asked.complete(Unit)
                CompletableDeferred<String>().await()
            }
        }
        asked.await()
        caller.cancelAndJoin()
        assertEquals(emptyList(), session.settled, "a cancelled caller was recorded as a failed resolve")
    }
}

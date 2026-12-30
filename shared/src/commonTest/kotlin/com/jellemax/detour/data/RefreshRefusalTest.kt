package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which refused refresh signs the rider out, in Auth.kt (#467).
 *
 * Clearing the session is the expensive answer — the rider has to notice and
 * sign in again, and every account-scoped store is dropped meanwhile — so it is
 * reserved for the realm saying the grant is dead. Everything else a token
 * endpoint can answer with keeps the session.
 */
class RefreshRefusalTest {

    @Test
    fun invalidGrantEndsTheSession() {
        assertTrue(
            Auth.refreshRefusalEndsSession(
                400,
                """{"error":"invalid_grant","error_description":"Token is not active"}""",
            )
        )
    }

    @Test
    fun invalidGrantOnA401StillEndsTheSession() {
        assertTrue(Auth.refreshRefusalEndsSession(401, """{"error":"invalid_grant"}"""))
    }

    @Test
    fun aClientMisconfigurationKeepsTheSession() {
        assertFalse(Auth.refreshRefusalEndsSession(401, """{"error":"invalid_client"}"""))
        assertFalse(Auth.refreshRefusalEndsSession(400, """{"error":"unauthorized_client"}"""))
    }

    @Test
    fun somethingInFrontOfTheRealmKeepsTheSession() {
        assertFalse(Auth.refreshRefusalEndsSession(401, "<html><body>Sign in to the gateway</body></html>"))
        assertFalse(Auth.refreshRefusalEndsSession(400, ""))
    }

    @Test
    fun invalidGrantOnAnyOtherStatusKeepsTheSession() {
        // A 5xx is the realm failing, whatever its body says.
        assertFalse(Auth.refreshRefusalEndsSession(503, """{"error":"invalid_grant"}"""))
    }

    private val tokens = RefreshAnswer.Tokens("""{"access_token":"at"}""")
    private val grantDead = RefreshAnswer.Refused(400, """{"error":"invalid_grant"}""")
    private val gatewayDown = RefreshAnswer.Refused(502, "")

    @Test
    fun anAnswerForTheCurrentSessionIsActedOn() {
        assertEquals(RefreshAction.STORE, Auth.refreshAction(3, 3, tokens))
        assertEquals(RefreshAction.END_SESSION, Auth.refreshAction(3, 3, grantDead))
        assertEquals(RefreshAction.KEEP_SESSION, Auth.refreshAction(3, 3, gatewayDown))
    }

    @Test
    fun anAnswerForAnEndedSessionIsDiscarded() {
        // #1311: signed out, or signed in again, while the refresh was in flight.
        // Neither the old tokens nor the old refusal belong to what is there now.
        assertEquals(RefreshAction.DISCARD, Auth.refreshAction(3, 4, tokens))
        assertEquals(RefreshAction.DISCARD, Auth.refreshAction(3, 4, grantDead))
        assertEquals(RefreshAction.DISCARD, Auth.refreshAction(3, 4, gatewayDown))
    }
}

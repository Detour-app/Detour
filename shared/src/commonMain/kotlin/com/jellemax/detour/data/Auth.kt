package com.jellemax.detour.data

import com.jellemax.detour.drive.RoadTypeStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.ktor.http.parametersOf
import io.ktor.http.formUrlEncode
import okio.ByteString.Companion.decodeBase64

/** What the realm sent back to a refresh. */
internal sealed class RefreshAnswer(val code: Int, val body: String) {
    class Tokens(body: String) : RefreshAnswer(HTTP_OK, body)
    class Refused(code: Int, body: String) : RefreshAnswer(code, body)

    private companion object {
        const val HTTP_OK = 200
    }
}

/** What [Auth.settleRefresh] does with a [RefreshAnswer]. */
internal enum class RefreshAction { STORE, END_SESSION, KEEP_SESSION, DISCARD }

/**
 * The rider's session, which is now a Keycloak session.
 *
 * The backend no longer has a sign-in endpoint: it validates tokens the
 * identity provider minted and provisions a local account the first time it
 * sees a subject (see the API's CurrentUser). So everything that used to be
 * `/auth/login`, `/auth/register` and `/auth/reset` lives in the realm, and
 * what is left on this side is holding the tokens and keeping the access token
 * fresh.
 *
 * The browser leg — opening the realm's page, and drawing the CSPRNG bytes a
 * fresh verifier needs — is the only part that stays platform code, in
 * `app/auth/AuthBrowser.kt` and `iosApp/Detour/SignIn.swift`. The rest of the
 * authorization-code-with-PKCE flow, SHA-256 included, is shared in `Oidc.kt`
 * in this same module. Everything after the redirect — exchanging the code,
 * keeping the access token fresh — is plain HTTP and lives here, because
 * refreshing has one rule that must not be got wrong twice.
 */
object Auth {

    /** The realm's own client for native apps: public, PKCE, no secret to leak. */
    const val CLIENT_ID = "detour-app"

    /** Registered on `detour-app` in the realm. Changing one without the other
     *  turns every sign-in into `invalid_redirect_uri`. */
    const val REDIRECT_URI = "detour://auth/callback"

    /** Refresh this far before the access token actually expires, so a request
     *  that takes a moment to reach the server does not arrive expired. */
    private const val REFRESH_SKEW_MS = 60_000L

    /**
     * Serialises refreshes. The realm sets `revokeRefreshToken` with
     * `refreshTokenMaxReuse: 0`, which makes a refresh token single-use: two
     * requests refreshing concurrently would both present the same token, and
     * the second one presenting it is exactly what Keycloak treats as a replay
     * — it kills the whole session. So refreshing is one-at-a-time, and the
     * losers re-read what the winner stored.
     */
    private val refreshLock = Mutex()

    /** Bounds [resolveRiderId] to one resolve in flight, the same debounce
     *  shape [ConvoysStore.resolveUnknown] uses for the same reason: without
     *  it, a burst of concurrent [bearer] calls before the first `/me`
     *  answers would each open their own request instead of waiting on the
     *  one already in flight and reusing its result.
     *
     *  [SingleFlight] rather than a bare [Mutex] because this particular work
     *  re-enters itself: the `/me` request that resolves the id is an
     *  authenticated request, and [bearer] resolves the id. A `kotlinx`
     *  [Mutex] is not reentrant, so that second entry waited on a lock its own
     *  caller held and never came back — see [SingleFlight]'s own doc. */
    private val riderIdResolveGate = SingleFlight()

    /** Set once a resolve has been attempted this session and come back
     *  without an id — a refused token, an unreachable server, anything
     *  [resolveRiderId] swallows. Without this, [bearer] would retry the
     *  same failing `/me` call on every single authenticated request rather
     *  than once per session; see [resolveRiderId] for where it is checked
     *  and [clear] for why it is reset there alongside the id itself. */
    private var riderIdResolveFailed = false

    val username: StateFlow<String> = Settings.authUsername

    /**
     * Bumped every time a session starts as well as every time [clear] ends
     * one — [store] bumps it when [establishesSession][store] is true, which
     * is [exchangeCode]'s call and not [refresh]'s (see [store]'s own doc for
     * why a routine access-token refresh must not count). [FriendsStore.reload],
     * its two siblings, [FriendsStore.refreshOwn] and [FriendFog.refresh] each
     * capture this at the start of an action and check it again before
     * committing a result that took a round trip to produce — if it has moved
     * on, the session that started the action is not the one this store holds
     * any more, whether because it signed out, was 401'd, switched identity
     * providers, signed back in as the same rider, or — the reason the
     * establish side of this exists — a different rider signed in while the
     * action was still running. (A server switch that keeps the same issuer
     * does *not* bump this — [RoutingServer.save] only calls [clear] on an
     * issuer change, see its own doc — but that is still the same rider, so
     * it is not a case this guard needs to catch.) One exception since realm
     * discovery: a rider whose issuer came from the server, not from the
     * settings field, does bump this on a server change, because [save] cannot
     * probe the new server to find out whether it names the same realm. Failing
     * closed is deliberate — a needless re-sign-in beats a refresh token
     * presented to a realm that did not mint it.
     *
     * That last case is what a bump on [clear] alone cannot catch: without it,
     * one epoch value spans "rider A signed out" through the whole of rider
     * B's session, so a write started in the gap between them (e.g.
     * [FriendsStore.refreshOwn], which has no [signedIn] guard of its own —
     * see its doc) reads as current for the whole of B's session once it
     * begins, not just for the instant it was actually valid in.
     *
     * It is also why this is a counter and not [username]: two round trips
     * for the same handle are not guaranteed to land in request order, so
     * equality on the username alone would miss a sign-out-then-sign-in-as-
     * yourself, and would not catch a blank-to-blank transition through no
     * session at all either.
     */
    private val _sessionEpoch = MutableStateFlow(0)
    internal val sessionEpoch: StateFlow<Int> = _sessionEpoch.asStateFlow()

    /** A session exists on this device. Whether it is still live is only
     *  knowable by using it, which is what [bearer] does. */
    val signedIn: Boolean get() = Settings.refreshToken.value.isNotBlank()

    private fun endpoint(name: String): String {
        // Read through RoutingServer rather than BuildDefaults directly: a build
        // published to a store ships no baked issuer, so the rider's own value is
        // the only one there will ever be.
        val issuer = RoutingServer.issuer(RoutingServer.loadCustom())
        if (issuer.isBlank()) throw AuthException("No identity provider configured")
        return "$issuer/protocol/openid-connect/$name"
    }

    /**
     * An access token good for the next [REFRESH_SKEW_MS], refreshing first if
     * the stored one is not.
     *
     * `@Throws` because Swift calls this now: `ConvoyLiveClient.swift` hands
     * it to `ConvoyRelay.run` as the bearer supplier. Without the annotation a
     * Kotlin/Native `suspend` function propagates only `CancellationException`
     * and every other exception terminates the process — so an expired refresh
     * token, a realm that refuses, or an unconfigured issuer would kill the app
     * rather than surface as `lastError`, and a Swift `try?` cannot catch it
     * because the abort happens on this side of the bridge. See [SyncClient]'s
     * own note for the rule, and `docs/IOS_PORT.md` for why the earlier sweep
     * missed this one: it annotated what Swift called *at the time*, and
     * nothing called `bearer` from Swift until the relay did.
     *
     * Also where an install that was already signed in when it upgraded gets
     * its rider id filled in. [resolveRiderId] otherwise only runs after
     * [exchangeCode] or [refresh] — an install with a still-valid access
     * token can go the full 15 minutes to its next refresh, or longer, before
     * either fires, and every id comparison in the app (`isMe`, ownership,
     * the circle self-filter) stays blank the whole time. Calling it here
     * closes that window on the very next call instead.
     *
     * Called directly rather than launched: this function is already
     * `suspend`, so there is no scope to reach for and none to invent —
     * `commonMain` does not own one (see `Platform.kt`'s own doc). It costs
     * nothing once [resolveRiderId]'s own guard sees a non-blank id, which is
     * the steady state, and [riderIdResolveFailed] stops a failing `/me` from
     * being retried on every call once it is not. Both guards are checked
     * inside [resolveRiderId] itself, so this call is a plain suspend call
     * like any other — not a round trip on every request.
     */
    @Throws(Exception::class)
    suspend fun bearer(): String {
        if (!signedIn) throw AuthException("Sign in to sync")
        resolveRiderId()
        if (!expiringSoon()) return Settings.accessToken.value

        refreshLock.withLock {
            // Someone else may have refreshed while this call waited.
            if (!expiringSoon()) return Settings.accessToken.value
            return refresh()
        }
    }

    /**
     * Forces a refresh after a request came back `401`, and reports whether the
     * access token actually changed.
     *
     * [bearer] cannot do this: it short-circuits on [expiringSoon], and a token
     * refused for a reason other than expiry is not expiring. This is the only
     * way to establish which of the two things a `401` meant — see [Api].
     *
     * [staleToken] is the token the refused request carried. Inside the lock it
     * is compared against the current one: if another caller already refreshed
     * while this one waited, the token has moved on and there is nothing to do
     * but retry with it. Without that check, N concurrent requests meeting the
     * same `401` would each spend a refresh, and on a rotating refresh token
     * (ASVS 5.0.0 V10.4.5) the losers would invalidate the winner's.
     *
     * Returns false when there is no session to refresh, so the caller reports
     * the server's own error rather than inventing a sign-in problem.
     *
     * Throws [AuthException] when the *provider* rejects the refresh token,
     * because [refresh] clears the session in that case — which is the one case
     * [clear] is documented for.
     */
    internal suspend fun refreshAfterRefusal(staleToken: String): Boolean {
        if (!signedIn) return false
        refreshLock.withLock {
            if (Settings.accessToken.value != staleToken) return true
            refresh()
            return Settings.accessToken.value != staleToken
        }
    }

    private fun expiringSoon(): Boolean =
        Settings.accessToken.value.isBlank() ||
            Settings.accessTokenExpiresAtMs.value - REFRESH_SKEW_MS <= nowMs()

    /**
     * Trades the authorization code for tokens. Called once per sign-in, by the
     * platform code that owns the browser leg; [verifier] is the PKCE secret
     * that never left the device, and is what makes an intercepted code useless.
     */
    suspend fun exchangeCode(code: String, verifier: String) {
        val response = try {
            post("token", mapOf(
                "grant_type" to "authorization_code",
                "client_id" to CLIENT_ID,
                "code" to code,
                "redirect_uri" to REDIRECT_URI,
                "code_verifier" to verifier,
            ))
        } catch (e: HttpStatusException) {
            // The body is the only thing that says *why*, and this is the one leg
            // of sign-in with no UI of its own — the browser has already closed by
            // the time it runs. Letting HttpStatusException through surfaces
            // "HTTP 401", which reads identically whether the realm refused the
            // client, refused the code, or was never reached at all.
            throw AuthException(tokenFailureMessage(e.code, e.body))
        }
        // The realm that answered must be the realm we pinned. Checked here and
        // not in [store] because [refresh] also calls store, and a refresh
        // response carries no ID token.
        //
        // ASVS 5.0.0 V10.2.2: discovering the issuer at runtime makes this a
        // client that can interact with more than one authorization server,
        // which is what a mix-up attack needs. Only the token-response leg is
        // implemented; the authorization-response `iss` (RFC 9207) is not,
        // because requiring it would break an older Keycloak and tolerating its
        // absence is the bypass. That gap is recorded in the pull request, not
        // closed here.
        val pinned = RoutingServer.issuer(RoutingServer.loadCustom())
        val signed = idTokenIssuer(response)
        if (signed != pinned) {
            throw AuthException(
                if (signed.isBlank()) {
                    "The realm returned no usable ID token, so this sign-in " +
                        "could not be verified. Try again."
                } else {
                    "Sign-in came back from a different realm than the one " +
                        "configured, so it was refused. Check the sign-in realm " +
                        "under Settings."
                }
            )
        }
        store(response, establishesSession = true)
        // After the store, so the slots already read as signed in; before the
        // reconcile, so a first rider's signed-out key is what it compares. Also
        // wipes whatever an earlier session left in the account slot (#905).
        HereKeySync.startAccount()
        resolveRiderId()
        HereKeySync.reconcile()
    }

    /**
     * The local account id, which only the server knows.
     *
     * Not derivable from the token: `sub` identifies the rider to the realm, and
     * this backend keys on its own row. #133 chose the local id over `sub` so a
     * circle member list does not broadcast every rider's identity-provider
     * subject to every peer, and this request is the price of that choice.
     *
     * A failure is not fatal and is not retried here. Most of what compares an
     * id fails closed while it is blank — no delete affordance, no `isMe` —
     * but not everything did: `CircleNotifyPolicy.planCatchUp`'s self-filter
     * compared `it.riderId != myId`, and a blank `myId` matched nothing, so
     * it let a rider's own arrivals and departures back through instead of
     * dropping them — fail *open*, the same defect this codebase already
     * shipped once with handle-based comparisons. `planCatchUp` now refuses
     * to plan anything at all on a blank id (see its own doc) rather than
     * depending on every caller getting this right, but resolving the id
     * promptly is still what keeps it — and every other id comparison — from
     * running blank for longer than it has to, which is why [bearer] now
     * calls this from its fast path too, not just after a token exchange or
     * refresh.
     *
     * Skipped once the id is already known, so this does not re-fetch `/me` on
     * every refresh (roughly every 15 minutes), nor on every call through
     * [bearer], for nothing. Safe because [clear] blanks the id in the same
     * write that blanks `refreshToken` and `auth_scope_key` — on sign-out, on a
     * 401, and on an issuer change — so a new session always starts from a
     * blank id and resolves exactly once, and a stale id can never survive into
     * a different rider's session. [resolveRiderIdForSession] holds up the other
     * end of that: a `/me` answer that outlives its session is not written.
     *
     * Also skipped once [riderIdResolveFailed] is set, which is the other half
     * of that same budget: [bearer] calls this on every authenticated request,
     * and without this guard a server that is down or a token `/me` refuses
     * would mean one extra failed round trip per request for the rest of the
     * session. [riderIdResolveGate] bounds concurrent callers hitting this
     * before either guard applies to one `/me` in flight rather than one each;
     * the check is repeated once the lock is held because another caller may
     * have already resolved — or already failed — while this one waited.
     */
    private suspend fun resolveRiderId() {
        if (Settings.authRiderId.value.value.isNotEmpty() || riderIdResolveFailed) return
        riderIdResolveGate.runOnce {
            if (Settings.authRiderId.value.value.isNotEmpty() || riderIdResolveFailed) return@runOnce
            resolveRiderIdForSession(
                epoch = { sessionEpoch.value },
                signedIn = { signedIn },
                fetch = { Rider.me().id.value },
                settle = { id -> if (id.isNotEmpty()) Settings.setRiderId(id) else riderIdResolveFailed = true },
            )
        }
    }

    /**
     * What a refused token request actually said, in a sentence a rider can act
     * on and a maintainer can search for.
     *
     * Two kinds of body arrive here and they are not treated alike. An OAuth
     * error response is JSON carrying `error` and `error_description`
     * (RFC 6749 §5.2) — the realm describing its own refusal, and safe to repeat
     * back verbatim. Anything else is somebody else's output: an access
     * gateway's sign-in page is the common case, and it is HTML of unbounded
     * length that would otherwise land in a snackbar. So a recognised body is
     * quoted and an unrecognised one is only classified, which is ASVS 5.0.0
     * V16.5.1 read from the client side.
     *
     * Same shape as [Api]'s own `errorMessage`, deliberately not the same
     * function: that one reads RFC 7807 `detail`/`title`, and against an OAuth
     * body it returns null and falls back to "HTTP 401" — which is the bug this
     * exists to remove.
     *
     * `internal` rather than private because the test for it is the point: these
     * strings are the whole diagnosis, so they get asserted rather than eyeballed.
     */
    internal fun tokenFailureMessage(code: Int, body: String): String {
        if (body.isBlank()) return "The identity provider returned HTTP $code with no body"

        val json = runCatching { jsonObjectOf(body) }.getOrNull()
            ?: return "The identity provider returned HTTP $code and the body was " +
                "not JSON — something in front of the realm answered instead of " +
                "the realm itself"

        val error = json.optString("error")
        val description = json.optString("error_description")
        if (description.isNotBlank()) {
            return if (error.isBlank()) description else "$description ($error)"
        }
        if (error.isBlank()) {
            return "The identity provider returned HTTP $code and a body with no " +
                "OAuth error in it"
        }
        return explainOAuthError(error)
    }

    /**
     * The bare error codes worth translating, because each names something
     * specific misconfigured at the realm and none of them says so on its own.
     *
     * `invalid_client` earns its place first: it is the failure that looks most
     * like success. The browser leg completes, the rider authenticates, the
     * redirect lands — and only then is the token call refused, because a
     * confidential client wants a secret this app deliberately does not ship.
     */
    private fun explainOAuthError(error: String): String = when (error) {
        "invalid_grant" ->
            "The authorization code was refused (invalid_grant) — it expired, it " +
                "was already spent, or the redirect URI does not match the one " +
                "registered on $CLIENT_ID"
        "invalid_client" ->
            "The realm did not accept the client (invalid_client) — $CLIENT_ID is " +
                "most likely registered as confidential, and a client that needs " +
                "a secret cannot be driven from an app that ships none"
        "unauthorized_client" ->
            "The client may not use this grant (unauthorized_client) — check that " +
                "the standard flow is enabled on $CLIENT_ID"
        "unsupported_grant_type" ->
            "The realm does not offer the authorization-code grant " +
                "(unsupported_grant_type)"
        "invalid_request" ->
            "The realm rejected the request as malformed (invalid_request)"
        "invalid_scope" ->
            "The realm refused the requested scopes (invalid_scope) — openid, " +
                "profile and email must all be allowed on $CLIENT_ID"
        else -> "The identity provider refused the sign-in ($error)"
    }

    /**
     * Ends the session at the identity provider as well as on this device. A
     * failing revoke must not strand the user signed in on a device they are
     * trying to sign out of, so the local clear happens either way — the same
     * rule the old `/auth/logout` call followed.
     */
    suspend fun signOut() {
        val refreshToken = Settings.refreshToken.value
        try {
            if (refreshToken.isNotBlank()) {
                post("logout", mapOf(
                    "client_id" to CLIENT_ID,
                    "refresh_token" to refreshToken,
                ))
            }
        } catch (e: Exception) {
            // Offline, or the session was already gone. Clearing is what
            // matters — deliberately including a CancellationException here
            // rather than the `catch (e: CancellationException) { throw e }`
            // this module otherwise always leads with: if the coroutine
            // running this call is itself cancelled mid-revoke, `clear()`
            // below must still run, or a rider who tapped "Sign out" and
            // immediately navigated away would stay signed in on this
            // device with nothing left to reset the local state.
        }
        clear()
    }

    /** Forgets the session without telling the provider — for the one case where
     *  the provider has already told *us* the session is gone. Clears the handle
     *  as well: it is what the screens read to decide whether anyone is signed
     *  in, and a name left behind is a screen that thinks someone is.
     *
     *  Also resets [FriendsStore], [ConvoysStore], [CirclesStore] and
     *  [FriendFog] — every singleton in this module that caches another
     *  rider's data with no reset path of its own. They are per-account state
     *  living in objects with no lifecycle: nothing tears one down when a
     *  session ends, so without this, the next sign-in on the same device
     *  renders the previous rider's friend list, leaderboard, circle places
     *  and arrival/departure events, and shared fog-of-war traces — behind a
     *  spinner or an error banner, since every one of those screens shows
     *  last-known-good data while it reloads (see [FriendsState]'s own doc).
     *  This lives here, once, rather than in each screen's own effect,
     *  because [clear] is called from five places — [signOut], [refresh] when
     *  the token endpoint rejects the refresh token, and the three realm
     *  changes in `RoutingServer` (`save`, `rememberDiscoveredIssuer`,
     *  `clearCustom`) — and a screen that forgets to reset on any one of them
     *  is a screen that leaks another rider's data.
     *
     *  Note [Api] is deliberately *not* on that list: a 401 there used to clear
     *  and no longer does, for the reason its own comment gives. */
    fun clear() {
        // Read before the session is blanked below. A link held for joining a convoy is only the
        // ended session's to drop; with no session it is waiting for this sign-in (#763).
        val endsSession = signedIn
        // Bumped before the write, the same discipline [store] uses for the
        // establish side of this same guard (see its own doc) — kept
        // consistent rather than opposite disciplines on the two sides of
        // one mechanism.
        _sessionEpoch.update { it + 1 }
        Settings.setSession("", "", 0L, "", "")
        // Same write, not a later one: a signed-out install that still answers
        // to a departed rider's id is #73 with a new field to carry it.
        Settings.setRiderId("")
        // The account's HERE key leaves with the session; a signed-out key stays (#905).
        HereKeySync.clearAccount()
        // A departed rider's failed resolve must not suppress the next rider's:
        // without this reset, signing in again after a `/me` failure would keep
        // skipping [resolveRiderId] for a session that never actually tried.
        riderIdResolveFailed = false
        FriendsStore.reset()
        ConvoysStore.reset()
        ConvoyInvitesStore.reset()
        if (endsSession) ConvoyJoinStore.reset()
        CirclesStore.reset()
        PlannedRidesStore.reset()
        FriendFog.clear()
        AccountScope.clear()
        resetAccountScopedStores()
    }

    /** The stores that hold a rider's file contents in memory. Everything else
     *  reads through to the file on every call, so moving the directory is all
     *  those need.
     *
     *  `internal` rather than private so a test can call it directly, the same
     *  shortcut [com.jellemax.detour.drive.ConvoyRelay.clearMembershipForSessionChange]
     *  and [CirclePresence.discardEvaluatorsIfSessionChanged] exist for: actually
     *  moving a session means writing [Settings], which needs platform prefs this
     *  module's test target does not have. Without the seam this function — the
     *  whole point of the task — has no coverage at all, which is the exact gap a
     *  review found in the circle-presence slice. */
    internal fun resetAccountScopedStores() {
        SavedPlaces.reset()
        SavedPlaceLabels.reset()
        RouteStore.reset()
        MunicipalityStore.reset()
        VisitedMunicipalities.reset()
        TraceStore.reset()
        RiderTotals.reset()
        SpeedCameraStore.reset()
        SpeedLimitStore.reset()
        RoadTypeStore.reset()
        FeatureFlags.reset()
    }

    /**
     * Spends the stored refresh token on a new pair.
     *
     * The request and the [store] that follows it run [NonCancellable] (#467).
     * The realm rotates the refresh token on every use, so the moment it answers
     * the token on disk is dead. A caller cancelled between the answer and the
     * write — a screen closing, a sync job stopped — used to drop the new token
     * on the floor, and the next refresh presented the dead one, got
     * `invalid_grant`, and signed the rider out. Both halves have to be inside:
     * cancelling the request itself is just as bad, since the realm may already
     * have rotated by the time the client gives up on the reply. [resolveRiderId]
     * stays outside: it is a separate request with nothing to lose to a cancel.
     *
     * Like the other `withContext(NonCancellable)` in `commonMain`
     * ([Account.deleteAccount]), it picks no dispatcher (architecture.md §2.1),
     * only shields the block from its caller's cancellation, and the caller's
     * dispatcher still runs it.
     */
    private suspend fun refresh(): String {
        withContext(NonCancellable) { postRefreshAndStore() }
        resolveRiderId()
        return Settings.accessToken.value
    }

    private suspend fun postRefreshAndStore() {
        // Before the refresh token is read, so a session that ends any time after
        // this line is noticed when the answer arrives (#1311).
        val startedEpoch = sessionEpoch.value
        val answer = try {
            RefreshAnswer.Tokens(post("token", mapOf(
                "grant_type" to "refresh_token",
                "client_id" to CLIENT_ID,
                "refresh_token" to Settings.refreshToken.value,
            )))
        } catch (e: HttpStatusException) {
            RefreshAnswer.Refused(e.code, e.body)
        }
        settleRefresh(startedEpoch, answer)
    }

    /**
     * Acts on what the realm answered: returns once the new tokens are stored and
     * throws [AuthException] otherwise, which is also what keeps [refresh] from
     * going on to [resolveRiderId] for a session that is gone.
     *
     * [startedEpoch] is [sessionEpoch] from before the request. `internal` so a
     * test can end the session between the two without a network seam.
     */
    internal fun settleRefresh(startedEpoch: Int, answer: RefreshAnswer) {
        val failure = when (refreshAction(startedEpoch, sessionEpoch.value, answer)) {
            RefreshAction.STORE -> return store(answer.body, establishesSession = false)
            RefreshAction.END_SESSION -> {
                clear()
                AuthRefusal.message("Session expired — sign in again", AuthRefusal.SESSION_ENDED)
            }
            // The realm or whatever sits in front of it, and the session is still
            // good. Same translation as the sign-in leg gets: letting the
            // HttpStatusException through surfaced "HTTP 502" and nothing about
            // which of the two answered.
            RefreshAction.KEEP_SESSION -> tokenFailureMessage(answer.code, answer.body)
            RefreshAction.DISCARD -> "The session ended while it was being refreshed"
        }
        throw AuthException(failure)
    }

    /**
     * What a refresh answer is allowed to do. An answer for a session that has
     * since ended does nothing (#1311): [clear], [signOut] and [exchangeCode] do
     * not take [refreshLock], so the session can end while the request is out.
     * Storing the answer would sign the rider back in, or hand an old realm's
     * token to a new one; clearing on it would end a session it says nothing
     * about.
     */
    internal fun refreshAction(startedEpoch: Int, currentEpoch: Int, answer: RefreshAnswer): RefreshAction = when {
        startedEpoch != currentEpoch -> RefreshAction.DISCARD
        answer is RefreshAnswer.Tokens -> RefreshAction.STORE
        refreshRefusalEndsSession(answer.code, answer.body) -> RefreshAction.END_SESSION
        else -> RefreshAction.KEEP_SESSION
    }

    /**
     * Whether a refused refresh means the realm has ended the session, which is
     * the one case [clear] is for.
     *
     * Only an OAuth `invalid_grant` says that (RFC 6749 §5.2): the refresh token
     * expired past the 90-day idle horizon, was revoked, or was replayed. This
     * used to clear on any 400 or 401, and both arrive for reasons that leave the
     * session intact (#467): `invalid_client` or `unauthorized_client` from a
     * realm whose client settings changed, and an HTML or empty body from a
     * proxy, gateway or captive portal answering in the realm's place. Signing
     * the rider out fixes none of those, and it drops every account-scoped
     * store on the way.
     *
     * `internal` so the decision can be tested with literals; [refresh] itself
     * reaches [Settings] and the network.
     */
    internal fun refreshRefusalEndsSession(code: Int, body: String): Boolean {
        if (code != 400 && code != 401) return false
        val error = runCatching { jsonObjectOf(body).optString("error") }.getOrDefault("")
        return error == "invalid_grant"
    }

    private suspend fun post(name: String, form: Map<String, String>): String =
        Http.request(
            method = "POST",
            url = endpoint(name),
            body = parametersOf(form.mapValues { listOf(it.value) }).formUrlEncode(),
            contentType = Http.FORM_URLENCODED,
        )

    /**
     * Writes [tokenResponse] into [Settings], bumping [sessionEpoch] first
     * when [establishesSession] is true.
     *
     * [exchangeCode] passes true: that call is a brand-new session by
     * definition, the one place this device goes from "no session" (or
     * someone else's) to a rider's own. [refresh] passes false: refreshing
     * the access token continues the *same* session — [bearer] only calls it
     * while [signedIn] was already true — and bumping the epoch there would
     * discard a store action that legitimately spans a background refresh
     * (a reload in flight when the 15-minute access token happens to expire)
     * even though nothing about the session actually changed. See
     * [sessionEpoch]'s own doc for why the establish side still has to exist
     * despite that.
     *
     * `internal` rather than private because the test for it is the point,
     * the same reason [tokenFailureMessage] is: proving the epoch bumps (or
     * doesn't) needs to call this directly, since `Settings.init()` — real
     * platform prefs — never runs in this module's test target (see
     * `RouteStoreLoadOrderTest`'s doc for the same constraint, which this
     * reuses: the write into [Settings] below throws for lack of a Context
     * before it can do anything, and by then the bump above has already
     * happened).
     */
    internal fun store(tokenResponse: String, establishesSession: Boolean) {
        val o = jsonObjectOf(tokenResponse)
        val access = o.optString("access_token")
        if (access.isBlank()) throw AuthException("The identity provider returned no token")

        if (establishesSession) _sessionEpoch.update { it + 1 }

        val subject = subjectFrom(access)
        val username = usernameFrom(access)
            .ifBlank { carriedUsername(subject, securePrefs().string("auth_scope_key"), Settings.authUsername.value) }
        val scopeKey = AccountScope.keyFrom(subject = subject, username = username)
        // `auth_scope_key` is persisted on both paths while the live
        // AccountScope only moves on the establish path below, and that
        // divergence is deliberate: an install that was already signed in
        // when it upgraded reaches [refresh] long before it reaches
        // [exchangeCode], and this is where that install first records which
        // bucket it owns. It is no longer the *only* thing that records it —
        // [AccountScope.keyAtLaunch] derives the same key from the same token
        // one launch earlier, precisely so the bucket is not left unclaimed
        // for a whole session — but the persist still saves the next launch
        // from re-deriving it, and it is the only writer once the key changes.
        Settings.setSession(
            accessToken = access,
            // Absent on a client configured without refresh tokens: keep the one
            // we have rather than silently downgrading the session to 15 minutes.
            refreshToken = o.optString("refresh_token").ifBlank { Settings.refreshToken.value },
            expiresAtMs = nowMs() + o.optLong("expires_in", 0L) * 1000L,
            username = username,
            scopeKey = scopeKey,
        )

        if (establishesSession) {
            // Adoption and the scope move are one call, in that order, and
            // both facts are load-bearing — see adoptAndActivate, which is
            // where they can be asserted. They used to be two lines here,
            // where nothing could reach them.
            AccountFiles.adoptAndActivate(fileSystem, appFilesDir(), scopeKey)
            resetAccountScopedStores()
        }
    }

    /**
     * The handle the realm issued, read out of the token rather than asked for
     * over a second request. It is also what the backend provisions the local
     * account under, so the two cannot disagree.
     *
     * Signature verification is deliberately absent: this token came from the
     * provider over TLS and is only being read for a label. The party that has
     * to verify it is the API, which does.
     */
    internal fun usernameFrom(accessToken: String): String {
        val payload = accessToken.split(".").getOrNull(1) ?: return ""
        val json = payload.decodeBase64()?.utf8() ?: return ""
        return runCatching { jsonObjectOf(json).optString("preferred_username") }.getOrDefault("")
    }

    /**
     * The `iss` the realm signed into the ID token, or `""` when the response
     * carries none or it does not parse.
     *
     * Read unverified, exactly as [usernameFrom] and [subjectFrom] are, and for
     * a narrower purpose than it might look: this is not standing in for
     * signature validation, which the API performs and which is what actually
     * protects the session. It answers one question — did this token come back
     * from the realm we sent the rider to — and that question is only worth
     * asking because the issuer is now stated by the API server rather than
     * typed by a person. See ASVS 5.0.0 V10.2.2.
     *
     * Normalised like every other issuer in this codebase, so a realm that
     * emits a trailing slash does not fail a comparison that is a match.
     */
    internal fun idTokenIssuer(tokenResponse: String): String {
        val idToken = runCatching { jsonObjectOf(tokenResponse).optString("id_token") }
            .getOrDefault("")
        val payload = idToken.split(".").getOrNull(1) ?: return ""
        val json = payload.decodeBase64()?.utf8() ?: return ""
        return normalisedAddress(
            runCatching { jsonObjectOf(json).optString("iss") }.getOrDefault("")
        )
    }

    /**
     * The provider's stable identifier for this rider, read out of the same
     * token payload [usernameFrom] reads. Used to name the on-disk bucket
     * their files live in, which is why `sub` is preferred over the handle:
     * a rider who renames themselves must not lose their history.
     *
     * Signature verification is deliberately absent for the same reason it is
     * in [usernameFrom] — this token arrived from the provider over TLS and
     * is being read for a label. The API is the party that has to verify it,
     * and does.
     */
    internal fun subjectFrom(accessToken: String): String {
        val payload = accessToken.split(".").getOrNull(1) ?: return ""
        val json = payload.decodeBase64()?.utf8() ?: return ""
        return runCatching { jsonObjectOf(json).optString("sub") }.getOrDefault("")
    }

    /**
     * The stored username, but only when [subject] identifies the same rider the
     * stored bucket belongs to — blank otherwise.
     *
     * [usernameFrom] reads `preferred_username` out of the **access token**, and
     * an access token is the resource server's artifact: RFC 9068 and the OAuth
     * 2.0 BCP both tell clients to treat it as opaque, so its shape is not a
     * contract this client can rely on. An opaque or encrypted token, a realm
     * that drops the claim, or a provider that changes the payload all make that
     * read come back blank without anything in this repo changing.
     *
     * What must not happen then is the previous value being carried forward: on
     * an account switch that names the second rider as the first, and every
     * `isMe` comparison and the `place.ownerId` check in the app agrees with
     * it. A blank name is a visible bug; a wrong name is a silent one.
     *
     * Same-rider is decided through the account-scope key rather than by storing
     * the subject: [AccountScope.keyFrom] is `subject.ifEmpty { username }`
     * hashed, so with a subject present the username is not an input and the key
     * for this token can be compared against the one already persisted.
     */
    internal fun carriedUsername(subject: String, storedScopeKey: String, stored: String): String {
        if (subject.isEmpty() || storedScopeKey.isEmpty()) return ""
        val keyForThisToken = AccountScope.keyFrom(subject = subject, username = "")
        return if (keyForThisToken == storedScopeKey) stored else ""
    }
}

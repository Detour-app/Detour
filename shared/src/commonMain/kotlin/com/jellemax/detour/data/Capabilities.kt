package com.jellemax.detour.data

/**
 * What one deployment says it can do.
 *
 * [schema] and [features] are read even when this client does not recognise
 * their values, because the server's own rule is that unknown is ignored rather
 * than refused — see `docs/BACKEND_SPEC.md` §15.5. That is what lets an app
 * older than the server it is pointed at keep working.
 */
internal data class ServerCapabilities(
    val schema: Int,
    val features: List<String>,
    /** Blank when the server has the endpoint but names no realm. */
    val idpIssuer: String,
    /** Blank when the server does not announce its own GraphHopper instance
     *  (issue #177) — absent on the wire, not present-but-empty. */
    val routingBaseUrl: String = "",
    /** Blank when the server does not announce its own Photon instance. */
    val geocoderBaseUrl: String = "",
    /** Blank when the server does not announce its own camera-data endpoint
     *  (issue #303). */
    val camerasBaseUrl: String = "",
    /** Blank when the server does not announce its own speed-limit-way endpoint
     *  (issue #379). */
    val speedLimitsBaseUrl: String = "",
    /** Blank when the server does not announce its own drivable-road endpoint
     *  (issue #380). */
    val roadsBaseUrl: String = "",
    /** Blank when the server does not announce its own municipality-boundary
     *  endpoint (issue #381). */
    val municipalityBaseUrl: String = "",
    /** Blank when the server does not announce its own point-of-interest endpoint
     *  (issue #383). */
    val poisBaseUrl: String = "",
)

/**
 * Feature strings a deployment may advertise, as wire contracts rather than
 * descriptions — the server's own `CapabilitiesResponse` spells them the same
 * way, so renaming one on either side breaks the pair. Only the strings a
 * client actually branches on are named; unknown ones are ignored, per
 * `docs/BACKEND_SPEC.md` §15.5.
 *
 * Distinct from [Features], and the distinction is the whole point: those are
 * decided when this app is built, these when the rider's own server was
 * configured. A build can have Firebase baked in and still be talking to a
 * deployment that has no credentials to send with.
 *
 * Plain vals rather than `const`, for the reason [Features] gives: a const in a
 * Kotlin object exports to Swift as a class member, an ordinary val as a
 * property on `ServerFeature.shared`.
 */
object ServerFeature {
    /** This deployment has Firebase credentials and can send Android wake-pings. */
    val PUSH_ANDROID = "push-android"

    /** This deployment has APNs credentials and can send iOS wake-pings. */
    val PUSH_IOS = "push-ios"
}

/**
 * Asking a deployment which realm to sign in against, instead of the rider
 * typing an address their server already knows.
 *
 * The split here is forced and worth stating: [parse], [acceptable],
 * [preferredDiscovered], [displaces] and [isDiscoveryDocument] are pure and
 * covered by `CapabilitiesTest`, while the fetches that feed them are not
 * covered at all. `Http`'s client is private with
 * no injection seam and this source set has no `MockEngine` — see the same note
 * on `AuthRetry.kt`. So every decision lives in a function that takes its
 * inputs as arguments, and the I/O is a thin wrapper with no judgement in it.
 */
internal object Capabilities {

    /**
     * Reads a capability document, or null when the body is not one.
     *
     * Null covers two real cases that must not be confused with a document
     * naming no realm: an access gateway's HTML sign-in page, and a proxy
     * answering `{}`. The type keeps them distinct — null here, an empty
     * `idpIssuer` there — though no consumer reads that distinction yet.
     */
    fun parse(body: String): ServerCapabilities? {
        val o = runCatching { jsonObjectOf(body) }.getOrNull() ?: return null
        // Absent, zero, negative, or not an integer all read back as optInt's
        // 0 default, and none of them is a capability document. A real one
        // always names its schema, and the server never emits 0.
        val schema = o.optInt("schema")
        if (schema < 1) return null
        val features = (o.optArray("features") ?: JsonArrayEmpty)
            .let { a -> a.indices.map { a.optString(it) } }
        return ServerCapabilities(
            schema = schema,
            features = features,
            // Shared with RoutingServer.pick via normalisedAddress, and Task 6
            // will route Auth.idTokenIssuer through the same function rather
            // than a separate copy. Without this a discovered issuer and the
            // identical typed one compare unequal, and the ID token's `iss` —
            // which carries no trailing slash — would refuse a sign-in that is
            // correct.
            idpIssuer = normalisedAddress(o.optObject("idp")?.optString("issuer").orEmpty()),
            // Same normalisation, same reason: RoutingServer.pick compares this
            // against a rider's typed address and needs the two to agree on
            // trailing-slash and whitespace before either wins.
            routingBaseUrl = normalisedAddress(o.optObject("routing")?.optString("baseUrl").orEmpty()),
            geocoderBaseUrl = normalisedAddress(o.optObject("geocoder")?.optString("baseUrl").orEmpty()),
            camerasBaseUrl = normalisedAddress(o.optObject("cameras")?.optString("baseUrl").orEmpty()),
            speedLimitsBaseUrl = normalisedAddress(o.optObject("speedLimits")?.optString("baseUrl").orEmpty()),
            roadsBaseUrl = normalisedAddress(o.optObject("roads")?.optString("baseUrl").orEmpty()),
            municipalityBaseUrl = normalisedAddress(o.optObject("municipality")?.optString("baseUrl").orEmpty()),
            poisBaseUrl = normalisedAddress(o.optObject("pois")?.optString("baseUrl").orEmpty()),
        )
    }

    /**
     * Whether a discovered issuer may be used at all.
     *
     * HTTPS or nothing: this string becomes the page a rider types their
     * password into and the token endpoint the authorization code is sent to,
     * and over plain HTTP the realm's signing keys can be swapped in transit —
     * which is what `IdpSettings.RequireHttpsMetadata` says on the server side.
     *
     * This is the *only* substantive control on a server-supplied issuer. The
     * ID-token `iss` check downstream cannot stand in for it: that compares
     * `iss` against this very value, so a hostile realm that echoes what it
     * advertised passes. Anything this function accepts is trusted from here on.
     */
    fun acceptable(issuer: String): Boolean {
        val (scheme, host) = schemeAndHost(issuer) ?: return false
        // Loopback over cleartext is the one carve-out, and the reason is that
        // the traffic never leaves the device, so there is no on-path attacker
        // to defend against. `BuildDefaults.idpIssuer` documents
        // http://localhost:7580/realms/detour as the dev value.
        //
        // Deliberately narrower than the full loopback set: `[::1]`,
        // `127.0.0.2`, `127.1` and the integer-collapsed forms are all refused.
        // That is the safe direction, and widening it needs a reason better
        // than symmetry.
        return scheme == "https://" || host == "localhost" || host == "127.0.0.1"
    }

    /**
     * The host [url] resolves to, or null when it is not `http://`/`https://`
     * with a parseable authority — the same shape [acceptable] refuses.
     *
     * Split out so a host *comparison* (an announced routing/geocoder base
     * against the API's own host) and [acceptable]'s scheme-and-loopback check
     * share one parse rather than two that could quietly disagree about what
     * "the host" of a malformed URL means.
     */
    fun hostOf(url: String): String? = schemeAndHost(url)?.second

    /**
     * The scheme (`"https://"` or `"http://"`) and host of [url], or null if it
     * is not that shape at all. `null` on anything [acceptable] would refuse for
     * shape reasons, before the loopback/HTTPS policy is even applied.
     */
    private fun schemeAndHost(url: String): Pair<String, String>? {
        val scheme = when {
            url.startsWith("https://") -> "https://"
            url.startsWith("http://") -> "http://"
            // Case-sensitive, so `HTTPS://` is refused. Fail-closed and
            // deliberate: a realm whose issuer is spelled that way already
            // fails the backend's own exact `iss` comparison.
            else -> return null
        }
        val authority = url.removePrefix(scheme).substringBefore('/')
        // Userinfo is what turns a host check into a host *prefix* check:
        // `localhost:8080@evil.example` has userinfo `localhost:8080` and host
        // `evil.example`, so truncating at the first colon reads an attacker's
        // credentials as the hostname. No OIDC issuer identifier carries
        // userinfo, so refusing the shape outright is both correct and simpler
        // than parsing it properly.
        if ('@' in authority) return null
        // `trim()` upstream only strips the ends, so an interior newline
        // survives into a string that becomes a URL.
        if (authority.any { it.isWhitespace() || it.isISOControl() }) return null
        // Whatever follows a colon here is treated as a port and never checked
        // for being numeric — deliberately: an invalid port cannot resolve
        // anywhere, so `toHttpUrlOrNull()` in `AuthBrowser` fails closed on it
        // with no route to a foreign host, and validating it here would buy
        // nothing.
        val host = authority.substringBefore(':')
        // A prefix check alone would accept a bare `https://`, which reaches
        // Auth.endpoint() as `https:///protocol/...` and fails as a malformed
        // URL instead of as the actionable "no realm advertised".
        if (host.isEmpty()) return null
        return scheme to host
    }

    /**
     * Which discovered issuer to use: the one just fetched, or the one kept
     * from the last successful probe.
     *
     * The stored value is not a cache in front of the fetch — the fetch always
     * runs at an interactive sign-in. It is what [Auth.refresh] falls back to on
     * a cold start with no network, and what carries a probe that failed. An
     * unacceptable fetched value loses to a good stored one, so a server that
     * starts answering with a plain-HTTP realm cannot downgrade a rider who
     * already had an HTTPS one.
     *
     * [fetchedAnswers] is whether the fetched realm's discovery document
     * fetched (#354). Shape alone is all [acceptable] checks, so a deployment
     * announcing a well-formed but wrong realm would otherwise displace a
     * working one and sign the rider out on the way. It only matters when
     * [displaces] says the fetched value would replace a different stored one:
     * with nothing stored there is nothing to protect, and a broken realm
     * fails at the browser exactly as it would have.
     */
    fun preferredDiscovered(fetched: String, stored: String, fetchedAnswers: Boolean): String = when {
        acceptable(fetched) && (fetchedAnswers || !displaces(fetched, stored)) -> fetched
        // Vetted again on the way out, not only on the way in. RoutingServer's
        // discoveredIssuer() now also vets on read, which is what actually
        // guards the Auth.refresh() path -- this re-vet is redundant with that
        // and kept anyway, so this function stays correct read in isolation
        // rather than depending on a caller applying the same check.
        stored.isNotBlank() && acceptable(stored) -> stored
        else -> ""
    }

    /**
     * Whether adopting [fetched] would replace a different, usable [stored]
     * issuer — the one case where [preferredDiscovered] wants proof the fetched
     * realm answers before taking it. Shared with the caller deciding whether
     * to make that round trip, so the two cannot disagree about when it counts.
     */
    fun displaces(fetched: String, stored: String): Boolean =
        acceptable(fetched) && acceptable(stored) && fetched != stored

    /**
     * Whether an answer fetched from [askedApi] is still about the configured
     * server. A probe can wait ten seconds, and a save or removal in that time
     * would otherwise file the old server's addresses under the new one (#1331).
     */
    internal fun stillFrom(askedApi: String, custom: ServerConfig?): Boolean =
        RoutingServer.apiBase(custom) == askedApi

    /**
     * Whether [body] reads as an OpenID discovery document: a JSON object
     * naming an issuer. An access gateway's HTML page or a proxy's `{}` is
     * not one, and neither is proof the realm exists.
     */
    fun isDiscoveryDocument(body: String): Boolean =
        runCatching { jsonObjectOf(body) }.getOrNull()?.optString("issuer").orEmpty().isNotBlank()

    /**
     * Whether [issuer]'s discovery document fetches. Untested for the reason
     * [fetch] gives; the judgement is in [isDiscoveryDocument].
     */
    suspend fun discoveryAnswers(issuer: String, headers: Map<String, String>): Boolean {
        val body = try {
            Http.get("$issuer/.well-known/openid-configuration", headers, readTimeoutMs = 10_000)
        } catch (e: Exception) {
            // Broad for the reason fetch gives: Swift reaches this.
            return false
        }
        return isDiscoveryDocument(body)
    }

    /**
     * Asks one deployment what it supports, or null when it does not say.
     *
     * Null covers every way that can happen and does not distinguish them,
     * because the caller's next move is the same for all of them: a server
     * predating this endpoint answers 404, an unreachable one throws, and a
     * gateway in front of it may answer with HTML. All three mean "no issuer
     * from this server right now", and the stored value is what carries the
     * gap.
     *
     * There is no test for this function. `Http`'s client is private with no
     * injection seam and this source set has no `MockEngine`, so it is kept as
     * close to no logic as it can be — every decision it would otherwise make
     * lives in [parse], [acceptable] and [preferredDiscovered], which are
     * covered.
     */
    suspend fun fetch(apiBase: String, headers: Map<String, String>): ServerCapabilities? {
        if (apiBase.isBlank()) return null
        val body = try {
            // Shorter than the 30s default: this runs between a rider tapping
            // Sign in and the browser opening, and a server that is not going
            // to answer should not hold that gap open.
            Http.get("$apiBase/api/capabilities", headers, readTimeoutMs = 10_000)
        } catch (e: Exception) {
            // Broad on purpose, and it must stay broad: this is reached from a
            // function Swift calls, where an escaping exception terminates the
            // process rather than arriving as an error. Nothing about a failed
            // probe is worth that.
            return null
        }
        return parse(body)
    }
}

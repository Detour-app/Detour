package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The decisions in issuer discovery that can be made without a network.
 *
 * They are separated from the fetch deliberately: `Http`'s client is private
 * with no injection seam and there is no `MockEngine` in this source set, so a
 * real request cannot be exercised here. Splitting the judgement out is the
 * same move `Auth.store(tokenResponse: String, …)` and
 * `Auth.tokenFailureMessage(code, body)` already make.
 */
class CapabilitiesTest {

    private val document = """
        {"schema":1,"features":["idp-discovery"],
         "idp":{"issuer":"https://idp.example/realms/detour"}}
    """.trimIndent()

    @Test
    fun aCapabilityDocumentYieldsItsSchemaFeaturesAndIssuer() {
        val caps = Capabilities.parse(document)
        assertEquals(1, caps?.schema)
        assertEquals(listOf("idp-discovery"), caps?.features)
        assertEquals("https://idp.example/realms/detour", caps?.idpIssuer)
    }

    @Test
    fun theIssuerIsNormalisedTheSameWayASavedOneIs() {
        // RoutingServer.pick trims and strips a trailing slash. A discovered
        // value that skipped that would compare unequal to the identical typed
        // one, and the ID token's `iss` carries no trailing slash — so a
        // mismatch here would refuse a sign-in that is actually correct.
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":" https://idp.example/realms/detour/ "}}"""
        )
        assertEquals("https://idp.example/realms/detour", caps?.idpIssuer)
    }

    @Test
    fun anUnknownFeatureOrFieldIsCarriedOrIgnoredButNeverRefused() {
        // The compatibility rule that lets an old app read a new server's
        // document. A higher schema is still read, not rejected.
        val caps = Capabilities.parse(
            """{"schema":7,"features":["idp-discovery","something-new"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "somethingElse":{"nested":true}}"""
        )
        assertEquals(7, caps?.schema)
        assertEquals(listOf("idp-discovery", "something-new"), caps?.features)
        assertEquals("https://idp.example/realms/detour", caps?.idpIssuer)
    }

    @Test
    fun aBodyThatIsNotACapabilityDocumentIsNotOne() {
        // An access gateway's HTML sign-in page is the common case, and a proxy
        // answering `{}` is the quiet one. Both must read as "no answer" rather
        // than as a document with a blank issuer.
        assertNull(Capabilities.parse("<html>Sign in to continue</html>"))
        assertNull(Capabilities.parse("{}"))
        assertNull(Capabilities.parse(""))
    }

    @Test
    fun aZeroSchemaIsNotACapabilityDocumentEither() {
        // optInt's own default for "absent", so a document that spells out
        // schema: 0 must be refused exactly like one with no schema field at
        // all — it cannot be told apart from "not a capability document".
        assertNull(Capabilities.parse("""{"schema":0,"features":[]}"""))
    }

    @Test
    fun aDocumentWithNoIssuerParsesButOffersNothing() {
        // A server that has the endpoint but states no realm. Distinct from an
        // unparseable body: the document is real, it just cannot help.
        val caps = Capabilities.parse("""{"schema":1,"features":[]}""")
        assertEquals(1, caps?.schema)
        assertEquals("", caps?.idpIssuer)
    }

    @Test
    fun aDocumentAnnouncingRoutingAndGeocoderYieldsBothBaseUrls() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":["routing-discovery","geocoder-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "routing":{"baseUrl":"https://gh.example"},
                "geocoder":{"baseUrl":"https://photon.example"}}"""
        )
        assertEquals("https://gh.example", caps?.routingBaseUrl)
        assertEquals("https://photon.example", caps?.geocoderBaseUrl)
    }

    @Test
    fun aDocumentWithNeitherFieldOffersNeitherBaseUrl() {
        // Every deployment running today: the fields are absent, not present
        // with a blank baseUrl, and both must read back blank either way.
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"}}"""
        )
        assertEquals("", caps?.routingBaseUrl)
        assertEquals("", caps?.geocoderBaseUrl)
    }

    @Test
    fun aDocumentAnnouncingSpeedLimitsYieldsItsBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":["speedlimits-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "speedLimits":{"baseUrl":"https://example.com"}}"""
        )
        assertEquals("https://example.com", caps?.speedLimitsBaseUrl)
    }

    @Test
    fun aDocumentWithNoSpeedLimitsFieldOffersNoBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"}}"""
        )
        assertEquals("", caps?.speedLimitsBaseUrl)
    }

    @Test
    fun aDocumentAnnouncingRoadsYieldsItsBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":["roads-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "roads":{"baseUrl":"https://example.com"}}"""
        )
        assertEquals("https://example.com", caps?.roadsBaseUrl)
    }

    @Test
    fun aDocumentWithNoRoadsFieldOffersNoBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"}}"""
        )
        assertEquals("", caps?.roadsBaseUrl)
    }

    @Test
    fun aDocumentAnnouncingMunicipalityYieldsItsBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":["municipality-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "municipality":{"baseUrl":"https://example.com"}}"""
        )
        assertEquals("https://example.com", caps?.municipalityBaseUrl)
    }

    @Test
    fun aDocumentWithNoMunicipalityFieldOffersNoBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"}}"""
        )
        assertEquals("", caps?.municipalityBaseUrl)
    }

    @Test
    fun aDocumentAnnouncingPoisYieldsItsBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":["pois-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "pois":{"baseUrl":"https://example.com"}}"""
        )
        assertEquals("https://example.com", caps?.poisBaseUrl)
    }

    @Test
    fun aDocumentWithNoPoisFieldOffersNoBaseUrl() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"}}"""
        )
        assertEquals("", caps?.poisBaseUrl)
    }

    @Test
    fun routingCanBeAnnouncedIndependentlyOfGeocoder() {
        // A self-hoster routinely runs one and not the other.
        val caps = Capabilities.parse(
            """{"schema":1,"features":["routing-discovery"],
                "idp":{"issuer":"https://idp.example/realms/detour"},
                "routing":{"baseUrl":"https://gh.example"}}"""
        )
        assertEquals("https://gh.example", caps?.routingBaseUrl)
        assertEquals("", caps?.geocoderBaseUrl)
    }

    @Test
    fun anAnnouncedRoutingBaseIsNormalisedTheSameWayTheIssuerIs() {
        val caps = Capabilities.parse(
            """{"schema":1,"features":[],"idp":{"issuer":"https://idp.example/realms/detour"},
                "routing":{"baseUrl":" https://gh.example/ "}}"""
        )
        assertEquals("https://gh.example", caps?.routingBaseUrl)
    }

    @Test
    fun onlyHttpsIsAcceptableForARemoteRealm() {
        assertTrue(Capabilities.acceptable("https://idp.example/realms/detour"))
        assertFalse(Capabilities.acceptable("http://idp.example/realms/detour"))
        assertFalse(Capabilities.acceptable(""))
        assertFalse(Capabilities.acceptable("ftp://idp.example/realms/detour"))
    }

    @Test
    fun loopbackOverPlainHttpStaysAcceptableForTheDevStack() {
        // BuildDefaults.idpIssuer documents http://localhost:7580/realms/detour
        // as the dev value. HTTPS-or-nothing is RFC 8414 §2's own rule for an
        // issuer identifier ("a URL that uses the 'https' scheme"); the
        // loopback carve-out is not that rule relaxed for OAuth native clients
        // — RFC 8252 §7.3's loopback carve-out is for a client's own redirect
        // URI, not a cleartext authorization server — but the same §8.3
        // reasoning by analogy: loopback traffic never leaves the device, so
        // there is no on-path attacker to defend against.
        // Any port, because a dev stack picks its own.
        assertTrue(Capabilities.acceptable("http://localhost:7580/realms/detour"))
        assertTrue(Capabilities.acceptable("http://127.0.0.1:8080/realms/detour"))
        // Not a carve-out for anything that merely mentions localhost.
        assertFalse(Capabilities.acceptable("http://localhost.evil.example/realms/detour"))
        // Same trap the other way round: a suffix match would let a hostile
        // domain masquerade as loopback by embedding it as a subdomain label.
        assertFalse(Capabilities.acceptable("http://127.0.0.1.evil.example/realms/detour"))
    }

    @Test
    fun userinfoIsRefusedOnBothSchemes() {
        // `localhost:8080@evil.example` has userinfo `localhost:8080` and
        // host `evil.example` — browsers, OkHttp and ktor all resolve it that
        // way. Truncating at the first colon (the naive approach) reads the
        // userinfo as the hostname, which turns the loopback host check into
        // a host *prefix* check and accepts any host at all over cleartext.
        // No OIDC issuer identifier carries userinfo, so the shape is refused
        // outright rather than parsed correctly.
        assertFalse(Capabilities.acceptable("http://localhost:@evil.example/realms/detour"))
        assertFalse(Capabilities.acceptable("http://localhost:8080@evil.example/realms/detour"))
        assertFalse(Capabilities.acceptable("http://127.0.0.1:8080@evil.example/realms/detour"))
        assertFalse(Capabilities.acceptable("https://user:pw@evil.example/realms/detour"))
    }

    @Test
    fun anAtSignOutsideTheAuthorityIsStillAcceptable() {
        // The `@` rejection is scoped to the authority, and that scoping is what
        // makes it correct rather than over-broad. Someone hardening it to a
        // whole-string `'@' in issuer` would refuse legitimate issuer paths, and
        // without this assertion nothing would catch it.
        assertTrue(Capabilities.acceptable("https://idp.example/realms/detour@x"))
    }

    @Test
    fun anInvalidPortIsAcceptedHereButFailsClosedDownstream() {
        // The port is never checked for being numeric, deliberately: an
        // invalid one cannot resolve anywhere, so AuthBrowser's
        // toHttpUrlOrNull() fails closed on it with no route to a foreign
        // host. Pinning this so nobody "closes the gap" by adding port
        // validation that buys nothing.
        assertTrue(Capabilities.acceptable("http://localhost:evil.example/realms/detour"))
    }

    @Test
    fun aSchemeWithNoHostIsRefused() {
        // A prefix check on the scheme alone would accept a bare "https://",
        // which reaches Auth.endpoint() as "https:///protocol/..." and fails
        // as a malformed URL rather than as "no realm advertised" — the wrong
        // failure mode for what is really a missing value.
        assertFalse(Capabilities.acceptable("https://"))
        assertFalse(Capabilities.acceptable("http://"))
    }

    @Test
    fun controlCharactersInTheAuthorityAreRefused() {
        // trim() only strips the ends; an interior tab, CR or LF survives it.
        // The sink is a URL, not a header: WHATWG requires tab/CR/LF to be
        // stripped *before* parsing, so "https://idp.example\r\nX-Injected: 1"
        // actually resolves to host "idp.examplex-injected" while still
        // reading as "idp.example" in a log line or a settings field. This
        // check closes that gap between what the value looks like and what it
        // resolves to, and RFC 8414 §2 independently forbids it in an issuer
        // identifier. Not load-bearing against the bypass itself, honestly:
        // the reviewer measured that disabling this check alone still finds
        // zero fail-opens. It buys legibility, not safety.
        assertFalse(Capabilities.acceptable("https://idp.example\r\nX-Injected: 1"))
    }

    @Test
    fun uppercaseSchemesAreRefused() {
        // Deliberate fail-closed, not an oversight: a realm whose issuer is
        // spelled with an uppercase scheme already fails the backend's own
        // exact `iss` comparison, so accepting it here would buy nothing.
        assertFalse(Capabilities.acceptable("HTTPS://idp.example/realms/detour"))
        assertFalse(Capabilities.acceptable("HtTp://localhost:7580/realms/detour"))
    }

    @Test
    fun theNarrowLoopbackSetIsDeliberate() {
        // These are all genuinely loopback addresses, and all refused on
        // purpose — the match is exactly "localhost" or "127.0.0.1", nothing
        // wider. Do not "fix" this by loosening it to cover the rest of the
        // loopback range; that widening needs its own justification.
        assertFalse(Capabilities.acceptable("http://[::1]:7580/realms/detour"))
        assertFalse(Capabilities.acceptable("http://127.1/realms/detour"))
        assertFalse(Capabilities.acceptable("http://127.0.0.2/realms/detour"))
        // The integer-collapsed forms the comment above names: decimal and
        // octal spellings of 127.0.0.1, both genuinely loopback, both refused.
        assertFalse(Capabilities.acceptable("http://2130706433/realms/detour"))
        assertFalse(Capabilities.acceptable("http://0177.0.0.1/realms/detour"))
    }

    @Test
    fun hostOfExtractsTheHostAloneFromAWellFormedUrl() {
        assertEquals("idp.example", Capabilities.hostOf("https://idp.example/realms/detour"))
        assertEquals("localhost", Capabilities.hostOf("http://localhost:7580/realms/detour"))
    }

    @Test
    fun hostOfIsNullForAnythingAcceptableWouldRefuseForItsShape() {
        // Same parse as acceptable(), so a routing/geocoder host comparison
        // cannot disagree with it about what counts as a host at all.
        assertEquals(null, Capabilities.hostOf(""))
        assertEquals(null, Capabilities.hostOf("ftp://idp.example"))
        assertEquals(null, Capabilities.hostOf("https://"))
        assertEquals(null, Capabilities.hostOf("http://localhost:8080@evil.example"))
    }

    @Test
    fun aFreshlyFetchedIssuerBeatsTheStoredOne() {
        assertEquals(
            "https://new.example/realms/detour",
            Capabilities.preferredDiscovered(
                fetched = "https://new.example/realms/detour",
                stored = "https://old.example/realms/detour",
                fetchedAnswers = true,
            ),
        )
    }

    @Test
    fun theStoredIssuerCarriesTheProbeThatFailed() {
        // This is what keeps a signed-in rider working offline: the fetch
        // returned nothing, and the value from the last successful probe is
        // still the right answer.
        assertEquals(
            "https://old.example/realms/detour",
            Capabilities.preferredDiscovered(
                fetched = "",
                stored = "https://old.example/realms/detour",
                fetchedAnswers = false,
            ),
        )
    }

    @Test
    fun anUnacceptableFetchedIssuerDoesNotDisplaceAGoodStoredOne() {
        // A server that starts answering with a plain-HTTP realm must not be
        // able to downgrade a rider who already had an HTTPS one.
        assertEquals(
            "https://old.example/realms/detour",
            Capabilities.preferredDiscovered(
                fetched = "http://idp.example/realms/detour",
                stored = "https://old.example/realms/detour",
                fetchedAnswers = true,
            ),
        )
    }

    @Test
    fun anUnacceptableStoredIssuerIsNeverReturnedEither() {
        // The store is only ever written with a value that passed acceptable()
        // today, but nothing re-vets it on the Auth.refresh() path and it
        // survives until the API address changes — so a value written under
        // looser rules must not outlive the tightening just because it is
        // sitting there unfetched.
        assertEquals(
            "",
            Capabilities.preferredDiscovered(
                fetched = "",
                stored = "http://evil.example/realms/detour",
                fetchedAnswers = false,
            ),
        )
    }

    @Test
    fun nothingFetchedAndNothingStoredIsBlank() {
        assertEquals("", Capabilities.preferredDiscovered(fetched = "", stored = "", fetchedAnswers = false))
    }

    @Test
    fun anAnnouncedRealmWhoseDiscoveryFailsDoesNotDisplaceTheStoredOne() {
        // #354: a well-formed but wrong announcement used to replace a working
        // realm and sign the rider out on the way.
        assertEquals(
            "https://old.example/realms/detour",
            Capabilities.preferredDiscovered(
                fetched = "https://new.example/realms/typo",
                stored = "https://old.example/realms/detour",
                fetchedAnswers = false,
            ),
            "#354: an announced realm with no discovery document must not displace a stored one",
        )
    }

    @Test
    fun withNothingStoredTheAnnouncedRealmIsUsedUnchecked() {
        // Nothing to protect, so no round trip is asked for, and the realm is
        // used as before — a broken one fails at the browser.
        assertFalse(Capabilities.displaces(fetched = "https://new.example/realms/detour", stored = ""))
        assertEquals(
            "https://new.example/realms/detour",
            Capabilities.preferredDiscovered(
                fetched = "https://new.example/realms/detour",
                stored = "",
                fetchedAnswers = false,
            ),
        )
    }

    @Test
    fun theSameRealmAgainNeedsNoDiscoveryCheck() {
        val realm = "https://idp.example/realms/detour"
        assertFalse(Capabilities.displaces(fetched = realm, stored = realm))
        assertEquals(realm, Capabilities.preferredDiscovered(realm, realm, fetchedAnswers = false))
    }

    @Test
    fun aNewRealmOverAStoredOneAsksForTheDiscoveryCheck() {
        assertTrue(
            Capabilities.displaces(
                fetched = "https://new.example/realms/detour",
                stored = "https://old.example/realms/detour",
            ),
        )
    }

    @Test
    fun aDiscoveryDocumentNamesAnIssuer() {
        assertTrue(
            Capabilities.isDiscoveryDocument(
                """{"issuer":"https://idp.example/realms/detour","authorization_endpoint":"x"}""",
            ),
        )
        assertFalse(Capabilities.isDiscoveryDocument("{}"), "a proxy's empty object is not one")
        assertFalse(Capabilities.isDiscoveryDocument("<html>sign in</html>"), "a gateway page is not one")
        assertFalse(Capabilities.isDiscoveryDocument("""{"issuer":""}"""))
    }

    // --- An answer that lands after the rider switched servers (#1331) ------

    @Test
    fun anAnswerFromTheStillConfiguredServerApplies() {
        assertTrue(Capabilities.stillFrom("https://a.example", ServerConfig(url = "https://a.example/")))
    }

    @Test
    fun anAnswerFromTheServerTheRiderJustLeftDoesNotApply() {
        assertFalse(Capabilities.stillFrom("https://a.example", ServerConfig(url = "https://b.example")))
        // Same general address, but the API now has its own.
        val split = ServerConfig(url = "https://a.example", apiUrl = "https://api.b.example")
        assertFalse(Capabilities.stillFrom("https://a.example", split))
    }

    @Test
    fun anAnswerFromARemovedServerDoesNotApply() {
        assertFalse(Capabilities.stillFrom("https://a.example", null))
    }

    @Test
    fun changingAnotherServicesAddressMidProbeKeepsTheAnswer() {
        val config = ServerConfig(url = "https://a.example", routingUrl = "https://gh.example")
        assertTrue(Capabilities.stillFrom("https://a.example", config))
    }
}

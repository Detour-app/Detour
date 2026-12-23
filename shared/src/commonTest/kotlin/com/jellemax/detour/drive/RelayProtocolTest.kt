package com.jellemax.detour.drive

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.data.jsonObjectOf
import com.jellemax.detour.data.optDouble
import com.jellemax.detour.data.optInt
import com.jellemax.detour.data.optLong
import com.jellemax.detour.data.optString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers RelayProtocol.kt: the convoy live-relay's wire protocol, ported from
 * two independent hand-rolled implementations (Android's `ConvoyLiveClient.kt`
 * and iOS's `ConvoyLiveClient.swift`) that agreed on every frame only by
 * construction, never by a test either could run.
 *
 * What this proves is internal consistency - that [RelayProtocol.decode] and
 * the builders agree with each other and with the field names read out of the
 * two existing clients while porting this. It proves nothing about the actual
 * relay, which is a deployed server neither this test nor anything else here
 * can reach: a field renamed on both the decoder and an assertion together
 * would still pass every test in this file while breaking every real convoy.
 * The two existing clients remain the ground truth for the wire shape.
 */
class RelayProtocolTest {

    // --- fixtures -------------------------------------------------------------

    private fun joinedFrame() = """{"type":"joined"}"""

    private fun leftFrame(user: String = "ada") = """{"type":"left","user":"$user"}"""

    private fun pttStartFrame(user: String = "ada") = """{"type":"ptt_start","user":"$user"}"""

    private fun pttEndFrame(user: String = "ada") = """{"type":"ptt_end","user":"$user"}"""

    private fun spinVoteFrame(user: String = "ada", index: Int = 1) =
        """{"type":"spin_vote","user":"$user","index":$index}"""

    private fun placeEventFrame(
        groupId: String = "g1",
        placeId: Long = 42L,
        placeName: String = "Home",
        user: String = "ada",
        kind: String = "arrive",
        tsMs: Long = 1_700_000_000_000L,
    ) = """{"type":"place_event","groupId":"$groupId","placeId":$placeId,"placeName":"$placeName",""" +
        """"user":"$user","kind":"$kind","ts":$tsMs}"""

    /** One `peers` row - the shape the `positions` frame batches. A `null`
     *  optional field is omitted from the row entirely, not sent as JSON
     *  null - matching what the relay actually does. */
    private fun peerRow(
        u: String = "ada",
        lat: String = "51.0",
        lon: Double = 4.0,
        h: Double? = 90.0,
        s: Double? = 42.0,
        ts: Long = 1_700_000_000_000L,
        ttl: Int? = 10,
        veh: String? = null,
    ): String {
        val fields = buildList {
            add(""""u":"$u"""")
            add(""""lat":$lat""")
            add(""""lon":$lon""")
            if (h != null) add(""""h":$h""")
            if (s != null) add(""""s":$s""")
            add(""""ts":$ts""")
            if (ttl != null) add(""""ttl":$ttl""")
            if (veh != null) add(""""veh":"$veh"""")
        }
        return "{${fields.joinToString(",")}}"
    }

    private fun positionsFrame(vararg rows: String) =
        """{"type":"positions","peers":[${rows.joinToString(",")}]}"""

    private fun spinOfferFrame(vararg candidates: String) =
        """{"type":"spin_offer","candidates":[${candidates.joinToString(",")}]}"""

    private fun candidate(
        lat: Double = 51.0,
        lon: Double = 4.0,
        distanceM: Double? = 1_200.0,
        durationS: Double? = 90.0,
        name: String? = "Scenic loop",
    ): String {
        val fields = buildList {
            add(""""lat":$lat""")
            add(""""lon":$lon""")
            if (distanceM != null) add(""""distanceM":$distanceM""")
            if (durationS != null) add(""""durationS":$durationS""")
            if (name != null) add(""""name":"$name"""")
        }
        return "{${fields.joinToString(",")}}"
    }

    // --- inbound: one test per frame, every field carried through -------------

    @Test
    fun joinedDecodesWithNoFields() {
        assertEquals(RelayEvent.Joined, RelayProtocol.decode(joinedFrame(), nowMs = 0))
    }

    @Test
    fun leftDecodesTheDepartingUsername() {
        val event = RelayProtocol.decode(leftFrame(user = "grace"), nowMs = 0)
        assertEquals(RelayEvent.Left(RiderId("grace")), event)
    }

    @Test
    fun pttStartDecodesTheTalkingUsername() {
        val event = RelayProtocol.decode(pttStartFrame(user = "linus"), nowMs = 0)
        assertEquals(RelayEvent.PttStart(RiderId("linus")), event)
    }

    @Test
    fun pttEndDecodesTheUsernameThatStoppedTalking() {
        val event = RelayProtocol.decode(pttEndFrame(user = "linus"), nowMs = 0)
        assertEquals(RelayEvent.PttEnd(RiderId("linus")), event)
    }

    @Test
    fun spinVoteDecodesTheVoterAndTheChosenIndex() {
        val event = RelayProtocol.decode(spinVoteFrame(user = "grace", index = 2), nowMs = 0)
        assertEquals(RelayEvent.SpinVote(RiderId("grace"), 2), event)
    }

    @Test
    fun placeEventDecodesThroughTheSharedCircleEventsParser() {
        // Not a second parser for this frame - RelayProtocol.decode hands the
        // whole object to placeEventFromRelayFrame (CircleEvents.kt), which
        // both apps are already required to agree on for the notification
        // text. This test only pins that decode() actually calls through and
        // wraps the result, not the parsing rules themselves.
        val event = RelayProtocol.decode(
            placeEventFrame(groupId = "circle-1", placeId = 7L, placeName = "School", user = "ada", kind = "depart"),
            nowMs = 0,
        )
        val relayEvent = (event as RelayEvent.PlaceEventReceived).relayEvent
        assertEquals("circle-1", relayEvent.groupId)
        assertEquals(7L, relayEvent.event.placeId)
        assertEquals("School", relayEvent.event.placeName)
        assertEquals("ada", relayEvent.event.riderId.value)
        assertEquals("depart", relayEvent.event.kind)
    }

    @Test
    fun spinOfferDecodesEveryCandidateField() {
        val frame = spinOfferFrame(
            candidate(lat = 51.1, lon = 4.1, distanceM = 5_000.0, durationS = 600.0, name = "Coast road"),
        )
        val event = RelayProtocol.decode(frame, nowMs = 0)
        val candidates = (event as RelayEvent.SpinOffer).candidates
        assertEquals(1, candidates.size)
        val c = candidates.single()
        assertEquals(51.1, c.lat)
        assertEquals(4.1, c.lon)
        assertEquals(5_000.0, c.distanceM)
        assertEquals(600.0, c.durationS)
        assertEquals("Coast road", c.name)
    }

    @Test
    fun spinOfferCandidateWithNoNameOrEtaDecodesThoseFieldsAsNull() {
        // distanceM/durationS/name are all optional on the wire - a member
        // sharing a spin has no route of its own for these until it commits.
        val frame = spinOfferFrame(candidate(distanceM = null, durationS = null, name = null))
        val c = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.SpinOffer).candidates.single()
        assertEquals(null, c.distanceM)
        assertEquals(null, c.durationS)
        assertEquals(null, c.name)
    }

    @Test
    fun positionsDecodesEveryFieldOfEveryPeer() {
        val frame = positionsFrame(
            peerRow(u = "ada", lat = "51.0", lon = 4.0, h = 90.0, s = 42.0, ts = 1_700_000_000_000L, ttl = 10),
        )
        val peers = (RelayProtocol.decode(frame, nowMs = 5_000L) as RelayEvent.Positions).peers
        assertEquals(1, peers.size)
        val p = peers.single()
        assertEquals("ada", p.riderId.value)
        assertEquals(51.0, p.lat)
        assertEquals(4.0, p.lon)
        assertEquals(90.0, p.headingDeg)
        assertEquals(42.0, p.speedKmh)
        assertEquals(1_700_000_000_000L, p.tsMs)
        // ttl of 10s -> 10_000ms past the given nowMs.
        assertEquals(5_000L + 10_000L, p.expiresAtMs)
    }

    @Test
    fun positionsWithNoOptionalHeadingOrSpeedDecodesThemAsNull() {
        val frame = positionsFrame(peerRow(h = null, s = null))
        val p = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.Positions).peers.single()
        assertEquals(null, p.headingDeg)
        assertEquals(null, p.speedKmh)
    }

    @Test
    fun positionsWithNoVehDecodesVehicleNameAsNull() {
        val p = (RelayProtocol.decode(positionsFrame(peerRow()), nowMs = 0) as RelayEvent.Positions).peers.single()
        assertEquals(null, p.vehicleName)
    }

    @Test
    fun positionsDecodesAnOptedInVehicleName() {
        val frame = positionsFrame(peerRow(veh = "The Triumph"))
        val p = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.Positions).peers.single()
        assertEquals("The Triumph", p.vehicleName)
    }

    @Test
    fun positionsCapsAnOversizeVehicleNameOnReceive() {
        // A peer's own client is not trusted to have enforced the cap itself -
        // #158's own point: capped on the way in, not just the way out.
        val overlong = "x".repeat(RelayProtocol.VEHICLE_NAME_MAX + 20)
        val frame = positionsFrame(peerRow(veh = overlong))
        val p = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.Positions).peers.single()
        assertEquals(RelayProtocol.VEHICLE_NAME_MAX, p.vehicleName?.length)
    }

    // --- unknown / malformed ----------------------------------------------

    @Test
    fun anUnknownTypeDecodesToNullRatherThanThrowing() {
        // A relay newer than this client must not crash it.
        assertNull(RelayProtocol.decode("""{"type":"some_future_frame","x":1}""", nowMs = 0))
    }

    @Test
    fun textThatIsNotJsonAtAllDecodesToNull() {
        assertNull(RelayProtocol.decode("not json at all", nowMs = 0))
    }

    @Test
    fun jsonThatIsNotAnObjectDecodesToNull() {
        assertNull(RelayProtocol.decode("[1,2,3]", nowMs = 0))
    }

    @Test
    fun anEmptyObjectWithNoTypeDecodesToNull() {
        assertNull(RelayProtocol.decode("{}", nowMs = 0))
    }

    // --- positions: malformed rows -----------------------------------------

    @Test
    fun positionsDropsAPeerWithABlankUAndKeepsTheRest() {
        val frame = positionsFrame(peerRow(u = "  "), peerRow(u = "grace"))
        val peers = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.Positions).peers
        assertEquals(listOf("grace"), peers.map { it.riderId.value })
    }

    @Test
    fun positionsDropsAPeerWithANaNLatAndKeepsTheRest() {
        // A row whose "lat" simply isn't a number - the shape that produces
        // Double.NaN out of the lenient opt* accessors this codec is built on.
        val frame = positionsFrame(peerRow(u = "ada", lat = "\"not-a-number\""), peerRow(u = "grace"))
        val peers = (RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.Positions).peers
        assertEquals(listOf("grace"), peers.map { it.riderId.value })
    }

    @Test
    fun positionsFallsBackToTheDefaultTtlWhenTtlIsMissing() {
        val frame = positionsFrame(peerRow(ttl = null))
        val p = (RelayProtocol.decode(frame, nowMs = 1_000L) as RelayEvent.Positions).peers.single()
        assertEquals(1_000L + RelayProtocol.FALLBACK_PEER_TTL_MS, p.expiresAtMs)
    }

    // --- the two divergences this codec deliberately resolved ------------
    //
    // Both existing clients disagreed here and shared code took Android's
    // stricter side, so iOS gains a guard it did not have. That is a chosen
    // behaviour change rather than a transcription, which is exactly why it
    // needs pinning: without these, a later edit could relax back to iOS's
    // laxer check and every other test in this file would still pass.

    @Test
    fun aWhitespaceOnlyUserIsRefusedOnEveryFrameThatCarriesOne() {
        // Android guarded with isNotBlank(), iOS only with !isEmpty, so a
        // whitespace handle was dropped on one platform and accepted on the
        // other. Refused everywhere now.
        assertNull(RelayProtocol.decode(leftFrame(user = "   "), nowMs = 0))
        assertNull(RelayProtocol.decode(pttStartFrame(user = "   "), nowMs = 0))
        assertNull(RelayProtocol.decode(pttEndFrame(user = "   "), nowMs = 0))
        assertNull(RelayProtocol.decode(spinVoteFrame(user = "   "), nowMs = 0))
    }

    // --- degenerate array shapes, which the two clients also split on -----

    @Test
    fun positionsWithNoPeersKeyAtAllIsRefused() {
        assertNull(RelayProtocol.decode("""{"type":"positions"}""", nowMs = 0))
    }

    @Test
    fun positionsWithEveryRowInvalidDecodesToAnEmptyUpdateRatherThanNothing() {
        // Not the same as a missing "peers": the relay did answer, it just had
        // nothing usable to say. A null here would be indistinguishable from a
        // frame the codec did not recognise.
        val frame = positionsFrame(peerRow(u = ""), peerRow(u = "  "))
        val event = RelayProtocol.decode(frame, nowMs = 0)
        assertTrue(event is RelayEvent.Positions, "expected Positions, got $event")
        assertTrue((event as RelayEvent.Positions).peers.isEmpty())
    }

    @Test
    fun spinOfferDropsAnInvalidCandidateAndKeepsTheRest() {
        // The same drop-bad-keep-good rule `positions` follows. Worth its own
        // test because Swift's array cast was all-or-nothing here: one bad
        // element took the whole offer with it, and an offer that loses
        // candidates silently is how two devices resolve one vote to two
        // different destinations.
        val frame = """{"type":"spin_offer","candidates":[""" +
            """{"lat":"nope","lon":4.0},{"lat":51.0,"lon":4.0,"name":"Kept"}]}"""
        val offer = RelayProtocol.decode(frame, nowMs = 0) as RelayEvent.SpinOffer
        assertEquals(listOf("Kept"), offer.candidates.map { it.name })
    }

    // --- the clock-skew defence: expiresAtMs tracks nowMs, never ts -------

    @Test
    fun aPeersExpiryMovesWithNowMsNotWithTheFramesOwnTimestamp() {
        // The reason expiresAtMs is computed rather than read off the wire:
        // `ts` comes off the sender's own clock, which may be minutes out in
        // either direction. If expiry were derived from `ts` instead, a
        // sender with a fast clock would linger long after going quiet and a
        // sender with a slow clock would vanish the instant its frame
        // arrived. Anchoring to the receiver's own nowMs is what makes
        // staleness mean "we stopped hearing from you", not "your clock says
        // something old".
        //
        // ts is pinned far from both nowMs values below, on purpose - if
        // expiresAtMs were (wrongly) derived from ts, it would not move at
        // all when nowMs does, and this assertion would catch it.
        val skewedTs = 0L
        val ttlSeconds = 10
        val frame = positionsFrame(peerRow(ts = skewedTs, ttl = ttlSeconds))

        val atEarlierArrival = (RelayProtocol.decode(frame, nowMs = 1_000L) as RelayEvent.Positions).peers.single()
        val atLaterArrival = (RelayProtocol.decode(frame, nowMs = 9_000L) as RelayEvent.Positions).peers.single()

        assertEquals(1_000L + ttlSeconds * 1_000L, atEarlierArrival.expiresAtMs)
        assertEquals(9_000L + ttlSeconds * 1_000L, atLaterArrival.expiresAtMs)
        // The whole point, stated directly: the two decodes of the identical
        // frame differ only because nowMs differed.
        assertTrue(atLaterArrival.expiresAtMs > atEarlierArrival.expiresAtMs)
    }

    // --- outbound: one test per builder, exact field names ------------------
    //
    // Read back with the same jsonObjectOf/opt* accessors RelayProtocol.kt
    // itself is built on (Json.kt), rather than a second hand-rolled reader -
    // this is the general-purpose JSON reading this codebase already has.

    @Test
    fun buildJoinProducesTypeAndGroupIdOnly() {
        val obj = jsonObjectOf(RelayProtocol.buildJoin("convoy-1"))
        assertEquals(setOf("type", "groupId"), obj.keys)
        assertEquals("join", obj.optString("type"))
        assertEquals("convoy-1", obj.optString("groupId"))
    }

    @Test
    fun buildLocationOmitsHeadingDegWhenNull() {
        val obj = jsonObjectOf(
            RelayProtocol.buildLocation(location = LatLon(51.0, 4.0), headingDeg = null, speedKmh = 42.0, tsMs = 123L),
        )
        // No groupId - location is unscoped, see buildLocation's own doc.
        assertEquals(setOf("type", "lat", "lon", "speedKmh", "ts"), obj.keys)
        assertEquals("location", obj.optString("type"))
        assertEquals(51.0, obj.optDouble("lat"))
        assertEquals(4.0, obj.optDouble("lon"))
        assertEquals(42.0, obj.optDouble("speedKmh"))
        assertEquals(123L, obj.optLong("ts"))
    }

    @Test
    fun buildLocationIncludesHeadingDegWhenPresent() {
        val obj = jsonObjectOf(
            RelayProtocol.buildLocation(location = LatLon(51.0, 4.0), headingDeg = 275.5, speedKmh = 0.0, tsMs = 0L),
        )
        assertEquals(setOf("type", "lat", "lon", "headingDeg", "speedKmh", "ts"), obj.keys)
        assertEquals(275.5, obj.optDouble("headingDeg"))
    }

    @Test
    fun buildLocationOmitsVehWhenVehicleNameIsNull() {
        val obj = jsonObjectOf(
            RelayProtocol.buildLocation(location = LatLon(51.0, 4.0), headingDeg = null, speedKmh = 42.0, tsMs = 123L),
        )
        assertEquals(false, obj.keys.contains("veh"))
    }

    @Test
    fun buildLocationIncludesVehWhenOptedIn() {
        val obj = jsonObjectOf(
            RelayProtocol.buildLocation(
                location = LatLon(51.0, 4.0),
                headingDeg = null,
                speedKmh = 42.0,
                tsMs = 123L,
                vehicleName = "The Triumph",
            ),
        )
        assertEquals("The Triumph", obj.optString("veh"))
    }

    @Test
    fun buildLocationCapsAnOversizeVehicleNameOnSend() {
        val overlong = "x".repeat(RelayProtocol.VEHICLE_NAME_MAX + 20)
        val obj = jsonObjectOf(
            RelayProtocol.buildLocation(
                location = LatLon(51.0, 4.0),
                headingDeg = null,
                speedKmh = 42.0,
                tsMs = 123L,
                vehicleName = overlong,
            ),
        )
        assertEquals(RelayProtocol.VEHICLE_NAME_MAX, obj.optString("veh").length)
    }

    @Test
    fun buildPttStartProducesTypeAndGroupIdOnly() {
        val obj = jsonObjectOf(RelayProtocol.buildPttStart("convoy-1"))
        assertEquals(setOf("type", "groupId"), obj.keys)
        assertEquals("ptt_start", obj.optString("type"))
    }

    @Test
    fun buildPttEndProducesTypeAndGroupIdOnly() {
        val obj = jsonObjectOf(RelayProtocol.buildPttEnd("convoy-1"))
        assertEquals(setOf("type", "groupId"), obj.keys)
        assertEquals("ptt_end", obj.optString("type"))
    }

    @Test
    fun aRetiredPttAudioFrameDecodesToNothing() {
        // The old base64 PCM frame: a relay that still sent one must not crash
        // anything, and voice now only ever arrives as a binary frame.
        assertNull(RelayProtocol.decode("""{"type":"ptt_audio","user":"ada","chunk":"Zm8="}""", nowMs = 0))
    }

    @Test
    fun buildJoinAddsTheVoiceOptInOnlyWhenAsked() {
        val plain = jsonObjectOf(RelayProtocol.buildJoin("convoy-1"))
        assertEquals(setOf("type", "groupId"), plain.keys)
        val voice = jsonObjectOf(RelayProtocol.buildJoin("convoy-1", voice = true))
        assertEquals(setOf("type", "groupId", "voice"), voice.keys)
        assertEquals("opus1", voice.optString("voice"))
    }

    @Test
    fun buildSpinVoteProducesTypeIndexAndGroupId() {
        val obj = jsonObjectOf(RelayProtocol.buildSpinVote("convoy-1", 2))
        assertEquals(setOf("type", "index", "groupId"), obj.keys)
        assertEquals(2, obj.optInt("index"))
    }

    @Test
    fun buildSpinOfferRoundTripsThroughDecode() {
        // spin_offer's array shape is awkward for the flat opt* accessors
        // above, so this asserts the builder's output the same way a real
        // caller would consume it: by decoding it straight back.
        val candidates = listOf(
            SpinCandidate(lat = 51.1, lon = 4.1, distanceM = 2_000.0, durationS = 300.0, name = "Loop"),
            SpinCandidate(lat = 51.2, lon = 4.2, distanceM = null, durationS = null, name = null),
        )
        val text = RelayProtocol.buildSpinOffer("convoy-1", candidates)
        val obj = jsonObjectOf(text)
        assertEquals(setOf("type", "candidates", "groupId"), obj.keys)
        assertEquals("convoy-1", obj.optString("groupId"))
        val decoded = (RelayProtocol.decode(text, nowMs = 0) as RelayEvent.SpinOffer).candidates
        assertEquals(candidates, decoded)
    }

    // --- break and regroup (#648) -------------------------------------------

    @Test
    fun breakRequestDecodesSenderAndPositionAndStampsArrival() {
        val event = RelayProtocol.decode(
            """{"type":"break_request","groupId":"g","user":"ada","lat":51.05,"lon":3.72}""",
            nowMs = 42L,
        )
        assertEquals(
            RelayEvent.BreakRequested(BreakRequest(RiderId("ada"), LatLon(51.05, 3.72), receivedAtMs = 42L)),
            event,
        )
    }

    @Test
    fun breakRequestWithoutASenderOrPositionDecodesToNull() {
        assertNull(RelayProtocol.decode("""{"type":"break_request","lat":51.0,"lon":3.7}""", nowMs = 0L))
        assertNull(RelayProtocol.decode("""{"type":"break_request","user":"ada","lat":51.0}""", nowMs = 0L))
    }

    @Test
    fun regroupPinDecodesPositionLabelAndHost() {
        val event = RelayProtocol.decode(
            """{"type":"regroup_pin","groupId":"g","user":"host","lat":50.75,"lon":3.6,"label":" Fuel ","clear":false}""",
            nowMs = 0L,
        )
        assertEquals(RelayEvent.RegroupPinChanged(RegroupPin(LatLon(50.75, 3.6), "Fuel", RiderId("host"))), event)
    }

    @Test
    fun regroupPinWithNoLabelDecodesANullLabel() {
        val event = RelayProtocol.decode(
            """{"type":"regroup_pin","user":"host","lat":50.75,"lon":3.6,"clear":false}""",
            nowMs = 0L,
        ) as RelayEvent.RegroupPinChanged
        assertNull(event.pin?.label)
    }

    @Test
    fun regroupPinLabelIsCappedOnReceive() {
        val long = "x".repeat(RelayProtocol.REGROUP_PIN_LABEL_MAX + 20)
        val event = RelayProtocol.decode(
            """{"type":"regroup_pin","user":"host","lat":50.75,"lon":3.6,"label":"$long"}""",
            nowMs = 0L,
        ) as RelayEvent.RegroupPinChanged
        assertEquals(RelayProtocol.REGROUP_PIN_LABEL_MAX, event.pin?.label?.length)
    }

    @Test
    fun regroupPinClearDecodesToANullPin() {
        assertEquals(
            RelayEvent.RegroupPinChanged(null),
            RelayProtocol.decode("""{"type":"regroup_pin","user":"host","clear":true}""", nowMs = 0L),
        )
    }

    @Test
    fun aRegroupPinThatIsNeitherASetNorAClearDecodesToNullRatherThanWipingThePin() {
        // No position and no clear flag: a broken frame, not a clear.
        assertNull(RelayProtocol.decode("""{"type":"regroup_pin","user":"host"}""", nowMs = 0L))
        assertNull(RelayProtocol.decode("""{"type":"regroup_pin","lat":50.0,"lon":3.0}""", nowMs = 0L))
    }

    @Test
    fun buildBreakRequestCarriesGroupAndPositionAndNoSender() {
        val obj = jsonObjectOf(RelayProtocol.buildBreakRequest("g", LatLon(51.0, 3.7)))
        assertEquals("break_request", obj.optString("type"))
        assertEquals("g", obj.optString("groupId"))
        assertEquals(51.0, obj.optDouble("lat"))
        assertEquals(3.7, obj.optDouble("lon"))
        assertTrue("user" !in obj)
    }

    @Test
    fun buildRegroupPinTrimsTheLabelAndOmitsABlankOne() {
        val labelled = jsonObjectOf(RelayProtocol.buildRegroupPin("g", LatLon(50.75, 3.6), "  Fuel  "))
        assertEquals("regroup_pin", labelled.optString("type"))
        assertEquals("Fuel", labelled.optString("label"))
        assertEquals(50.75, labelled.optDouble("lat"))
        assertTrue("clear" !in labelled)

        val blank = jsonObjectOf(RelayProtocol.buildRegroupPin("g", LatLon(50.75, 3.6), "   "))
        assertTrue("label" !in blank)
    }

    @Test
    fun buildRegroupPinClearCarriesTheFlagAndNoPosition() {
        val obj = jsonObjectOf(RelayProtocol.buildRegroupPinClear("g"))
        assertEquals("regroup_pin", obj.optString("type"))
        assertEquals("true", obj["clear"].toString())
        assertTrue("lat" !in obj && "lon" !in obj)
    }

    // --- binary voice frames (BACKEND_SPEC §11.3) ------------------------------

    /** What the relay does to an upstream frame before forwarding it: the
     *  same bytes with the talker's 16-byte id inserted after the groupId -
     *  the backend's `VoiceFrame.Relay`. */
    private fun relayed(up: ByteArray, sender: ByteArray): ByteArray =
        up.copyOfRange(0, 17) + sender + up.copyOfRange(17, up.size)

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun downFrame(packetBlock: ByteArray, version: Byte = 1): ByteArray =
        byteArrayOf(version) + hex(GROUP_HEX) + hex(SENDER_HEX) + packetBlock

    @Test
    fun voiceIdsAreBigEndianOnTheWire() {
        // The same vector LiveEndpointTests.Voice_ids_are_big_endian_on_the_wire
        // pins on the backend: .NET's `Guid(bytes, bigEndian: true)` reads
        // these bytes as GROUP_ID. Guid.ToByteArray()'s mixed-endian layout
        // would swap the first three groups.
        val up = RelayProtocol.buildVoiceFrame(GROUP_ID, listOf(byteArrayOf(0xF8.toByte())))!!
        assertContentEquals(byteArrayOf(1) + hex(GROUP_HEX) + byteArrayOf(0, 1, 0xF8.toByte()), up)

        val voice = RelayProtocol.parseVoiceFrame(relayed(up, hex(SENDER_HEX)))!!
        assertEquals(GROUP_ID, voice.groupId)
        assertEquals(SENDER_ID, voice.riderId.value)
    }

    @Test
    fun oneAndSixPacketFramesRoundTripThroughTheRelay() {
        val one = listOf(ByteArray(1000) { it.toByte() })
        // A one-byte packet is the smallest Opus packet there is (its TOC):
        // RFC 6716 §3.1. A zero-length one is refused at both ends, see below.
        val six = listOf(byteArrayOf(0xF8.toByte()), ByteArray(1000) { (it * 7).toByte() }) +
            List(4) { n -> ByteArray(60 + n) { n.toByte() } }
        for (packets in listOf(one, six)) {
            val up = RelayProtocol.buildVoiceFrame(GROUP_ID, packets)!!
            assertEquals(RelayProtocol.voiceFrameBytes(packets), up.size)
            val voice = RelayProtocol.parseVoiceFrame(relayed(up, hex(SENDER_HEX)))!!
            assertEquals(GROUP_ID, voice.groupId)
            assertEquals(RiderId(SENDER_ID), voice.riderId)
            assertEquals(packets.size, voice.packets.size)
            packets.zip(voice.packets).forEach { (sent, got) -> assertContentEquals(sent, got) }
        }
    }

    @Test
    fun aZeroLengthPacketIsRefusedAtBothEnds() {
        // The relay drops a whole frame for one (LiveFrames.VoiceFrame.TryParse),
        // so the client neither builds one nor accepts one.
        assertNull(RelayProtocol.buildVoiceFrame(GROUP_ID, listOf(byteArrayOf(1), ByteArray(0))))
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 1, 9, 0, 0))))
    }

    @Test
    fun buildRefusesWhatTheRelayWouldDrop() {
        assertNull(RelayProtocol.buildVoiceFrame("not-a-uuid", listOf(byteArrayOf(1))))
        assertNull(RelayProtocol.buildVoiceFrame(GROUP_ID, emptyList()))
        assertNull(RelayProtocol.buildVoiceFrame(GROUP_ID, List(7) { byteArrayOf(1) }))
        assertNull(RelayProtocol.buildVoiceFrame(GROUP_ID, List(4) { ByteArray(1100) }))
    }

    @Test
    fun parseRefusesAWrongVersion() {
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 1, 9), version = 2)))
        assertNotNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 1, 9))))
    }

    @Test
    fun parseRefusesATruncatedHeader() {
        val full = downFrame(byteArrayOf(0, 1, 9))
        assertNull(RelayProtocol.parseVoiceFrame(ByteArray(0)))
        assertNull(RelayProtocol.parseVoiceFrame(full.copyOf(20)))
        // Header complete but no packets at all.
        assertNull(RelayProtocol.parseVoiceFrame(full.copyOf(33)))
        // A length prefix cut in half.
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 1, 9, 0))))
    }

    @Test
    fun parseRefusesLengthsThatOverrunOrUnderrunTheFrame() {
        // Claims 5 bytes, carries 3.
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 5, 1, 2, 3))))
        // Claims 1 byte, carries 3: two bytes left over that are not a packet.
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(byteArrayOf(0, 1, 1, 2, 3))))
        // Seven packets.
        val seven = (0 until 7).flatMap { listOf<Byte>(0, 1, 9) }.toByteArray()
        assertNull(RelayProtocol.parseVoiceFrame(downFrame(seven)))
    }

    @Test
    fun parseRefusesAFrameOverFourKibPlusTheSenderId() {
        // The relay caps the upstream frame at 4 KiB and adds the 16-byte
        // sender id, so 4112 is the largest frame it can ever deliver.
        fun withOnePacket(size: Int) = downFrame(byteArrayOf((size ushr 8).toByte(), size.toByte()) + ByteArray(size) { 1 })
        val largest = withOnePacket(4096 + 16 - 33 - 2)
        assertEquals(4096 + 16, largest.size)
        assertNotNull(RelayProtocol.parseVoiceFrame(largest))
        assertNull(RelayProtocol.parseVoiceFrame(withOnePacket(4096 + 16 - 33 - 2 + 1)))
    }

    private companion object {
        const val GROUP_ID = "00112233-4455-6677-8899-aabbccddeeff"
        const val GROUP_HEX = "00112233445566778899aabbccddeeff"
        const val SENDER_ID = "ffeeddcc-bbaa-9988-7766-554433221100"
        const val SENDER_HEX = "ffeeddccbbaa99887766554433221100"
    }
}

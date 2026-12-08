package com.jellemax.detour.drive

import com.jellemax.detour.data.LatLon
import com.jellemax.detour.data.RelayPlaceEvent
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.data.jsonObjectOf
import com.jellemax.detour.data.objects
import com.jellemax.detour.data.optArray
import com.jellemax.detour.data.optBoolean
import com.jellemax.detour.data.optDouble
import com.jellemax.detour.data.optInt
import com.jellemax.detour.data.optLong
import com.jellemax.detour.data.optString
import com.jellemax.detour.data.placeEventFromRelayFrame
import com.jellemax.detour.data.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * One convoy rider or circle member's last-known fix, as the relay reports it
 * inside a `positions` frame.
 *
 * [expiresAtMs] is per peer rather than one client-wide constant, because a
 * convoy rider and a circle member now arrive on the same socket at wildly
 * different cadences - seconds against minutes. A single staleness window for
 * both either flickers circle members off the map between their updates or
 * leaves a dropped convoy rider frozen on it. The relay knows which tier a
 * sender is on, so it says (`ttl`), and [RelayProtocol.decode] turns that into
 * this absolute deadline - see its own doc for why that has to happen on
 * arrival rather than off the frame's own timestamp.
 */
data class FriendPosition(
    val riderId: RiderId,
    val lat: Double,
    val lon: Double,
    val headingDeg: Double?,
    val speedKmh: Double?,
    val tsMs: Long,
    val expiresAtMs: Long,
    /** The vehicle that rider opted to share (#158), or null - most peers,
     *  who never opted in, or a circle member, which never carries this at
     *  all. Untrusted, rider-authored text: capped at [RelayProtocol.VEHICLE_NAME_MAX]
     *  on the way in by [RelayProtocol.decode], not just on the way out. */
    val vehicleName: String? = null,
)

/**
 * One binary voice frame as the relay delivers it: [riderId] (the talker) sent
 * [packets] - 1 to [RelayProtocol.MAX_VOICE_PACKETS] Opus packets, 20 ms each,
 * in order - to convoy [groupId]. Ids are lowercase canonical UUID strings,
 * the same form the JSON frames carry them in. Not a data class: its packets
 * compare by reference.
 */
class IncomingVoice(val riderId: RiderId, val groupId: String, val packets: List<ByteArray>)

/** One `spin_offer` candidate, wire shape - see the relay protocol comment
 *  near `_valid_spin_offer` server-side. [distanceM]/[durationS] are whatever
 *  the sharer's own spin already knew; a member receiving them has no route
 *  of its own for these until it commits and asks for one. */
data class SpinCandidate(
    val lat: Double,
    val lon: Double,
    val distanceM: Double?,
    val durationS: Double?,
    val name: String?,
)

/**
 * A convoy's shared spin, either just sent by this device or just received
 * from a peer's.
 *
 * A **one-candidate** offer is not a sheet to vote on, it's the sharer
 * announcing the winner: every device that sees one commits it. That's the
 * whole reason [fromMe] exists - only the device that opened the round
 * decides when it's over and sends that closing offer, so a member whose
 * view of who's still live differs (a peer gone quiet for 20s is pruned from
 * a peer map on one phone and not another) can't resolve the same votes into
 * a different destination. Everyone commits off one frame instead of each
 * tallying their own answer.
 *
 * [fromMe] is never derived from the wire - a `spin_offer` frame itself
 * carries no such flag - so [RelayProtocol.decode] never produces one of
 * these directly; it's for the caller that already knows which side of a
 * round it's on to assemble.
 */
data class GroupSpin(val candidates: List<SpinCandidate>, val fromMe: Boolean)

/**
 * A convoy rider asking everyone to stop (#632), and where they were when
 * they asked. Any rider may send one. [receivedAtMs] is this device's clock
 * on arrival, not the sender's - the frame carries no time of its own, for
 * the same clock-skew reason [FriendPosition.expiresAtMs] is anchored to
 * arrival - so a screen can say how long ago someone asked.
 */
data class BreakRequest(val riderId: RiderId, val location: LatLon, val receivedAtMs: Long)

/**
 * The convoy's meeting point, dropped by the host (#632; only the host may
 * set or clear one, which the relay enforces). [label] is the place's name
 * if the host gave one - untrusted text, capped at
 * [RelayProtocol.REGROUP_PIN_LABEL_MAX] on the way in.
 */
data class RegroupPin(val location: LatLon, val label: String?, val setBy: RiderId)

/**
 * One inbound convoy-relay frame, decoded. Every frame the relay can send
 * that either app acts on has a subtype here; anything else - an `error`
 * frame, a future frame type an older client has never heard of - decodes to
 * `null` from [RelayProtocol.decode] rather than one of these, so a relay
 * newer than the client can't crash it.
 */
sealed class RelayEvent {
    /** The relay accepted this socket's most recent `join`. */
    data object Joined : RelayEvent()

    /** [riderId] left the group (or was evicted, or its socket dropped) -
     *  gone now, not in [RelayProtocol.FALLBACK_PEER_TTL_MS] when a staleness
     *  sweep would otherwise have caught up. */
    data class Left(val riderId: RiderId) : RelayEvent()

    /** Every peer the relay had queued for this socket, batched into one
     *  frame rather than one frame per peer: at eight riders that's one
     *  packet a round instead of seven, and the packet count is what a
     *  phone's radio actually pays for. A peer entry with a blank `u`, a NaN
     *  `lat` or `lon` is dropped from [peers] while the rest of the batch is
     *  kept - one bad row must not cost the whole update. */
    data class Positions(val peers: List<FriendPosition>) : RelayEvent()

    /** [riderId] started transmitting push-to-talk audio. The audio itself
     *  arrives in binary frames - see [RelayProtocol.parseVoiceFrame]. */
    data class PttStart(val riderId: RiderId) : RelayEvent()

    /** [riderId] stopped transmitting. */
    data class PttEnd(val riderId: RiderId) : RelayEvent()

    /** A circle arrival/departure notification, for whichever circle this
     *  socket is joined to that produced it - see [RelayPlaceEvent]. */
    data class PlaceEventReceived(val relayEvent: RelayPlaceEvent) : RelayEvent()

    /** A convoy's shared spin - see [GroupSpin] for what a one-candidate vs.
     *  multi-candidate list each mean. Always `fromMe = false` from the wire;
     *  the caller wraps it. */
    data class SpinOffer(val candidates: List<SpinCandidate>) : RelayEvent()

    /** [riderId] voted for the candidate at [index] (0-2) of whatever
     *  [SpinOffer] is currently on the table. */
    data class SpinVote(val riderId: RiderId, val index: Int) : RelayEvent()

    /** A rider asked the convoy for a break - see [BreakRequest]. */
    data class BreakRequested(val request: BreakRequest) : RelayEvent()

    /** The host dropped a new meeting point, or cleared it ([pin] null).
     *  Also what the relay replays right after a `joined`, so a rider back
     *  from a dropped connection learns a pin set while it was away. */
    data class RegroupPinChanged(val pin: RegroupPin?) : RelayEvent()
}

/**
 * The convoy live-relay's wire protocol: pure string-to-object decoding and
 * object-to-string building, nothing else. No socket, no state, no clock -
 * [decode] takes [nowMs] as a parameter rather than reading one itself, so a
 * test can pin the one behaviour that actually matters here without waiting
 * on a wall clock.
 *
 * This one file replaces two: the Kotlin and Swift clients each parsed and
 * built the same sixteen frame types by hand, field names typed out twice.
 * Both are still the authority on the wire format - this is a port, not a
 * redesign - but from here on there is exactly one place a field name can be
 * spelled wrong.
 */
object RelayProtocol {

    /** Used only for a peer whose frame carried no usable `ttl` - an older or
     *  broken relay. Matches what the clients used to hardcode for everyone:
     *  ~10 missed 2s updates, generous enough that a normal gap in GPS fixes
     *  doesn't flicker a marker, short enough that someone who actually
     *  dropped off stops being shown as live. */
    const val FALLBACK_PEER_TTL_MS = 20_000L

    /** A rider-authored vehicle name is capped on receive as well as on send
     *  (#158) - a peer's own client is not trusted to have enforced
     *  [com.jellemax.detour.data.Settings.VEHICLE_LABEL_MAX] itself, and this
     *  is display text rendered directly in a rider card. */
    const val VEHICLE_NAME_MAX = 40

    /** Matches the relay's own `RegroupPinLabelMaxLength`. Capped on receive
     *  too, for the same reason as [VEHICLE_NAME_MAX]: the label is rendered
     *  straight into a banner. */
    const val REGROUP_PIN_LABEL_MAX = 80

    // --- decoding ---------------------------------------------------------

    /** Decodes one inbound frame, or `null` when [text] isn't JSON at all, is
     *  JSON but not an object, names a `type` this client has no event for
     *  (a relay newer than the client, or `error` - callers that want that
     *  one read `type`/`message` off the raw text themselves), or is missing
     *  a field its type requires. [nowMs] anchors [FriendPosition.expiresAtMs]
     *  for a `positions` frame - see that branch below for why. */
    fun decode(text: String, nowMs: Long): RelayEvent? {
        val obj = try {
            jsonObjectOf(text)
        } catch (e: Exception) {
            return null
        }
        return when (obj.optString("type")) {
            "joined" -> RelayEvent.Joined
            "left" -> obj.optString("user").takeIf { it.isNotBlank() }?.let { RelayEvent.Left(RiderId(it)) }
            "positions" -> decodePositions(obj, nowMs)
            "ptt_start" -> obj.optString("user").takeIf { it.isNotBlank() }?.let { RelayEvent.PttStart(RiderId(it)) }
            "ptt_end" -> obj.optString("user").takeIf { it.isNotBlank() }?.let { RelayEvent.PttEnd(RiderId(it)) }
            "place_event" -> placeEventFromRelayFrame(obj)?.let { RelayEvent.PlaceEventReceived(it) }
            "spin_offer" -> decodeSpinOffer(obj)
            "spin_vote" -> decodeSpinVote(obj)
            "break_request" -> decodeBreakRequest(obj, nowMs)
            "regroup_pin" -> decodeRegroupPin(obj)
            else -> null
        }
    }

    private fun decodePositions(obj: JsonObject, nowMs: Long): RelayEvent.Positions? {
        val arr = obj.optArray("peers") ?: return null
        val peers = arr.objects().mapNotNull { o ->
            val user = o.optString("u")
            val lat = o.optDouble("lat")
            val lon = o.optDouble("lon")
            if (user.isBlank() || lat.isNaN() || lon.isNaN()) return@mapNotNull null
            val ttlSeconds = o.optInt("ttl", 0)
            FriendPosition(
                riderId = RiderId(user),
                lat = lat,
                lon = lon,
                headingDeg = o.optDouble("h").takeIf { !it.isNaN() },
                speedKmh = o.optDouble("s").takeIf { !it.isNaN() },
                tsMs = o.optLong("ts"),
                // Anchored to arrival rather than to the fix's own timestamp:
                // that one comes off the sender's clock, and a phone whose
                // clock is minutes out would otherwise vanish immediately or
                // linger forever.
                expiresAtMs = nowMs + if (ttlSeconds > 0) ttlSeconds * 1_000L else FALLBACK_PEER_TTL_MS,
                vehicleName = o.optString("veh").trim().take(VEHICLE_NAME_MAX).ifBlank { null },
            )
        }
        return RelayEvent.Positions(peers)
    }

    private fun decodeSpinOffer(obj: JsonObject): RelayEvent.SpinOffer? {
        val arr = obj.optArray("candidates") ?: return null
        val candidates = arr.objects().mapNotNull { o ->
            val lat = o.optDouble("lat")
            val lon = o.optDouble("lon")
            if (lat.isNaN() || lon.isNaN()) return@mapNotNull null
            SpinCandidate(
                lat = lat,
                lon = lon,
                distanceM = o.optDouble("distanceM").takeIf { !it.isNaN() },
                durationS = o.optDouble("durationS").takeIf { !it.isNaN() },
                name = o.optString("name").takeIf { it.isNotBlank() },
            )
        }
        // A new offer starts a fresh vote, even mid-round - the candidates it
        // names are a different sheet than whatever was being voted on
        // before. An offer with no valid candidates left after filtering is
        // not a round worth starting.
        if (candidates.isEmpty()) return null
        return RelayEvent.SpinOffer(candidates)
    }

    private fun decodeSpinVote(obj: JsonObject): RelayEvent.SpinVote? {
        val user = obj.optString("user")
        val index = obj.optInt("index", -1)
        if (user.isBlank() || index !in 0..2) return null
        return RelayEvent.SpinVote(RiderId(user), index)
    }

    private fun decodeBreakRequest(obj: JsonObject, nowMs: Long): RelayEvent.BreakRequested? {
        val user = obj.optString("user")
        val lat = obj.optDouble("lat")
        val lon = obj.optDouble("lon")
        if (user.isBlank() || lat.isNaN() || lon.isNaN()) return null
        return RelayEvent.BreakRequested(BreakRequest(RiderId(user), LatLon(lat, lon), receivedAtMs = nowMs))
    }

    private fun decodeRegroupPin(obj: JsonObject): RelayEvent.RegroupPinChanged? {
        val user = obj.optString("user")
        if (user.isBlank()) return null
        // A clear is its own flag rather than a missing position, so a
        // malformed set can never be mistaken for one and wipe the pin.
        if (obj.optBoolean("clear")) return RelayEvent.RegroupPinChanged(null)
        val lat = obj.optDouble("lat")
        val lon = obj.optDouble("lon")
        if (lat.isNaN() || lon.isNaN()) return null
        return RelayEvent.RegroupPinChanged(
            RegroupPin(
                location = LatLon(lat, lon),
                label = obj.optString("label").trim().take(REGROUP_PIN_LABEL_MAX).ifBlank { null },
                setBy = RiderId(user),
            ),
        )
    }

    // --- building -----------------------------------------------------------
    //
    // Every outbound frame but `location` names the convoy (or circle, for a
    // `join`) it belongs to explicitly, because the relay is keyed on the
    // *rider*, not the group: one socket holds several memberships at once,
    // and only these frames are genuinely group-scoped. `location` carries no
    // `groupId` at all - a fix belongs to whoever sent it, and the relay
    // resolves who may see it from that rider's memberships.

    /** [voice] adds `"voice":"opus1"`, which opts this connection into the
     *  relay's binary voice frames and `ptt_*` frames (BACKEND_SPEC §11.3).
     *  Left out, the relay sends this socket no voice traffic at all. */
    fun buildJoin(groupId: String, voice: Boolean = false): String = buildJsonObject {
        put("type", "join")
        put("groupId", groupId)
        if (voice) put("voice", VOICE_CODEC_OPUS1)
    }.string()

    fun buildLocation(
        location: LatLon,
        headingDeg: Double?,
        speedKmh: Double,
        tsMs: Long,
        vehicleName: String? = null,
    ): String = buildJsonObject {
        put("type", "location")
        put("lat", location.lat)
        put("lon", location.lon)
        // Omitted entirely rather than sent null - a fix with no bearing
        // (parked, or a platform that doesn't report one) says nothing about
        // heading rather than claiming zero.
        if (headingDeg != null) put("headingDeg", headingDeg)
        put("speedKmh", speedKmh)
        put("ts", tsMs)
        // Omitted, not sent blank - most riders never opt in (#158), and an
        // absent field is what an old server and an old peer both already
        // treat as "nothing to show".
        vehicleName?.trim()?.take(VEHICLE_NAME_MAX)?.ifBlank { null }?.let { put("veh", it) }
    }.string()

    fun buildPttStart(groupId: String): String = buildJsonObject {
        put("type", "ptt_start")
        put("groupId", groupId)
    }.string()

    fun buildPttEnd(groupId: String): String = buildJsonObject {
        put("type", "ptt_end")
        put("groupId", groupId)
    }.string()

    // --- binary voice frames ------------------------------------------------
    //
    // BACKEND_SPEC §11.3. Up: `0x01` · 16-byte groupId · 1-6 × (u16 BE length ·
    // Opus packet). Down: the same, with the 16-byte sender id after the
    // groupId. Ids are RFC 4122 byte order (`00112233-4455-…` -> `00 11 22 …`),
    // which is what .NET's `Guid(bytes, bigEndian: true)` reads.

    /** Builds one upstream voice frame for convoy [groupId] carrying
     *  [packets], or `null` when the frame would not be one the relay
     *  accepts: [groupId] not a UUID, no packets or more than
     *  [MAX_VOICE_PACKETS], an empty packet (RFC 6716 §3.1: every Opus packet
     *  has at least its TOC byte), or more than [MAX_VOICE_FRAME_BYTES] in
     *  total. Callers size batches with [voiceFrameBytes] first. */
    fun buildVoiceFrame(groupId: String, packets: List<ByteArray>): ByteArray? {
        val id = uuidBytes(groupId) ?: return null
        if (packets.isEmpty() || packets.size > MAX_VOICE_PACKETS) return null
        if (packets.any { it.isEmpty() || it.size > MAX_VOICE_PACKET_BYTES }) return null
        val size = voiceFrameBytes(packets)
        if (size > MAX_VOICE_FRAME_BYTES) return null
        val out = ByteArray(size)
        out[0] = VOICE_VERSION_1
        id.copyInto(out, VOICE_ID_OFFSET)
        var offset = VOICE_UP_HEADER_BYTES
        for (p in packets) {
            out[offset] = (p.size ushr 8).toByte()
            out[offset + 1] = p.size.toByte()
            p.copyInto(out, offset + 2)
            offset += 2 + p.size
        }
        return out
    }

    /** The size of the upstream frame [buildVoiceFrame] would build for
     *  [packets], header included. */
    fun voiceFrameBytes(packets: List<ByteArray>): Int =
        VOICE_UP_HEADER_BYTES + packets.sumOf { 2 + it.size }

    /**
     * Parses one downstream voice frame, or `null` for anything the relay
     * would never have sent: a version other than `0x01`, a header cut short,
     * no packets or more than [MAX_VOICE_PACKETS], an empty packet, lengths
     * that overrun the frame or leave bytes over, or a frame larger than an
     * upstream frame plus the sender id the relay inserts.
     */
    fun parseVoiceFrame(bytes: ByteArray): IncomingVoice? {
        if (bytes.size <= VOICE_DOWN_HEADER_BYTES || bytes.size > MAX_VOICE_DOWN_FRAME_BYTES) return null
        if (bytes[0] != VOICE_VERSION_1) return null
        val packets = ArrayList<ByteArray>(MAX_VOICE_PACKETS)
        var offset = VOICE_DOWN_HEADER_BYTES
        while (offset < bytes.size) {
            if (packets.size == MAX_VOICE_PACKETS || bytes.size - offset < 2) return null
            val length = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
            offset += 2
            if (length == 0 || length > bytes.size - offset) return null
            packets += bytes.copyOfRange(offset, offset + length)
            offset += length
        }
        return IncomingVoice(
            riderId = RiderId(uuidString(bytes, VOICE_ID_OFFSET + UUID_BYTES)),
            groupId = uuidString(bytes, VOICE_ID_OFFSET),
            packets = packets,
        )
    }

    /** [uuid]'s 16 bytes in RFC 4122 order, or `null` if it is not a
     *  canonical 8-4-4-4-12 UUID. Hand-rolled: commonMain has no
     *  `java.util.UUID`, and `kotlin.uuid` is still experimental. */
    internal fun uuidBytes(uuid: String): ByteArray? {
        if (uuid.length != UUID_STRING_LENGTH) return null
        if (UUID_DASHES.any { uuid[it] != '-' }) return null
        val hex = uuid.filter { it != '-' }
        if (hex.length != UUID_BYTES * 2) return null
        val out = ByteArray(UUID_BYTES)
        for (i in 0 until UUID_BYTES) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** The 16 bytes at [offset] as a lowercase canonical UUID string. */
    internal fun uuidString(bytes: ByteArray, offset: Int): String = buildString(UUID_STRING_LENGTH) {
        for (i in 0 until UUID_BYTES) {
            if (length in UUID_DASHES) append('-')
            val b = bytes[offset + i].toInt() and 0xFF
            append(HEX_DIGITS[b ushr 4])
            append(HEX_DIGITS[b and 0xF])
        }
    }

    /** `join`'s `voice` value for the one voice format there is. */
    const val VOICE_CODEC_OPUS1 = "opus1"

    /** The relay's `MaxVoiceFrameBytes`: the largest upstream frame it
     *  forwards, header included. */
    const val MAX_VOICE_FRAME_BYTES = 4 * 1024

    /** The relay's `MaxVoicePacketsPerFrame`. */
    const val MAX_VOICE_PACKETS = 6

    private const val VOICE_VERSION_1: Byte = 0x01
    private const val UUID_BYTES = 16
    private const val UUID_STRING_LENGTH = 36
    private val UUID_DASHES = setOf(8, 13, 18, 23)
    private const val HEX_DIGITS = "0123456789abcdef"
    private const val VOICE_ID_OFFSET = 1
    private const val VOICE_UP_HEADER_BYTES = 1 + UUID_BYTES
    private const val VOICE_DOWN_HEADER_BYTES = 1 + UUID_BYTES + UUID_BYTES

    /** A downstream frame is an upstream one plus the sender id. */
    private const val MAX_VOICE_DOWN_FRAME_BYTES = MAX_VOICE_FRAME_BYTES + UUID_BYTES

    /** The biggest packet that still fits a one-packet frame. */
    private const val MAX_VOICE_PACKET_BYTES = MAX_VOICE_FRAME_BYTES - VOICE_UP_HEADER_BYTES - 2

    fun buildSpinOffer(groupId: String, candidates: List<SpinCandidate>): String = buildJsonObject {
        put("type", "spin_offer")
        putJsonArray("candidates") {
            for (c in candidates) addJsonObject {
                put("lat", c.lat)
                put("lon", c.lon)
                c.distanceM?.let { put("distanceM", it) }
                c.durationS?.let { put("durationS", it) }
                c.name?.let { put("name", it) }
            }
        }
        put("groupId", groupId)
    }.string()

    fun buildSpinVote(groupId: String, index: Int): String = buildJsonObject {
        put("type", "spin_vote")
        put("index", index)
        put("groupId", groupId)
    }.string()

    fun buildBreakRequest(groupId: String, location: LatLon): String = buildJsonObject {
        put("type", "break_request")
        put("lat", location.lat)
        put("lon", location.lon)
        put("groupId", groupId)
    }.string()

    /** Sets the convoy's meeting point. The relay drops it unless this
     *  device's rider is the convoy's host. [label] is omitted when blank,
     *  not sent empty. */
    fun buildRegroupPin(groupId: String, location: LatLon, label: String?): String = buildJsonObject {
        put("type", "regroup_pin")
        put("lat", location.lat)
        put("lon", location.lon)
        label?.trim()?.take(REGROUP_PIN_LABEL_MAX)?.ifBlank { null }?.let { put("label", it) }
        put("groupId", groupId)
    }.string()

    fun buildRegroupPinClear(groupId: String): String = buildJsonObject {
        put("type", "regroup_pin")
        put("clear", true)
        put("groupId", groupId)
    }.string()
}

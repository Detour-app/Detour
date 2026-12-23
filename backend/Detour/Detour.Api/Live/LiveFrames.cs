using System.Buffers.Binary;
using System.Text.Json.Serialization;
using Detour.Domain;

namespace Detour.Api.Live;

/// <summary>
/// The live relay's wire vocabulary.
///
/// Frame names are the protocol, not an implementation detail: they are shared with the mobile
/// clients and with <c>docs/CIRCLES_AND_CONVOYS.md</c>. Keys are deliberately short on the
/// high-cadence frames — a position goes out several times a minute per peer, so every byte is
/// multiplied by peers × rounds × riders — and spelled out everywhere else, where clarity is
/// free.
/// </summary>
internal static class LiveFrameTypes
{
    // Client -> server.
    public const string Join = "join";
    public const string Location = "location";
    public const string DestinationOffer = "spin_offer";
    public const string DestinationVote = "spin_vote";
    public const string BreakRequest = "break_request";
    public const string RegroupPin = "regroup_pin";

    // Both directions: a client sends these to open and close a talk session, and the relay
    // forwards them, stamped with the talker, to opted-in convoy members.
    public const string PttStart = "ptt_start";
    public const string PttEnd = "ptt_end";

    /// <summary>
    /// The value of <c>join</c>'s optional <c>voice</c> field that opts a connection into voice
    /// traffic. A connection that never sent it gets no binary frame and no <c>ptt_*</c> frame.
    /// </summary>
    public const string VoiceOpus1 = "opus1";

    // Server -> client.
    public const string Joined = "joined";
    public const string Error = "error";
    public const string Positions = "positions";
    public const string Left = "left";
    public const string PlaceEvent = "place_event";
}

/// <summary>
/// Anything the relay writes to a socket. Position updates are the one mergeable kind — see
/// <see cref="LiveConnection"/> for why that distinction lives in the type system rather than in
/// a flag.
/// </summary>
public abstract record LiveOutbound;

/// <summary>
/// One peer's position, as it appears inside a <c>positions</c> frame.
///
/// <c>u</c> is the rider's account id. It is the identity and nothing else — a peer's
/// display handle comes from the group's membership, which the client already holds, so it
/// is not repeated on a frame that goes out several times a minute per peer.
///
/// <paramref name="TtlSeconds"/> is how long this fix should still be drawn before the peer is
/// treated as gone. It is per peer rather than a client-side constant because a convoy rider and
/// a circle member arrive on the same stream at wildly different cadences: a single hardcoded
/// staleness window either flickers circle members out between their updates or leaves a dropped
/// convoy rider frozen on the map.
///
/// <paramref name="VehicleName"/> is the vehicle that rider opted to share (#158) — null when
/// they have not, the same as an absent field to every existing client's `optString` reader
/// (see the Kotlin `RelayProtocol`'s own doc on that point).
/// </summary>
public sealed record PeerPosition(
    [property: JsonPropertyName("u")] Guid User,
    [property: JsonPropertyName("lat")] double Latitude,
    [property: JsonPropertyName("lon")] double Longitude,
    [property: JsonPropertyName("h")] double? HeadingDegrees,
    [property: JsonPropertyName("s")] double? SpeedKmh,
    [property: JsonPropertyName("ts")] long TimestampMs,
    [property: JsonPropertyName("ttl")] int TtlSeconds,
    [property: JsonPropertyName("veh")] string? VehicleName = null) : LiveOutbound;

/// <summary>A frame that is written as-is, in order, and never merged with its neighbours.</summary>
public sealed record LiveMessage(object Payload) : LiveOutbound;

/// <summary>
/// A binary frame written untouched, in queue order like <see cref="LiveMessage"/>. Voice only:
/// the bytes are built once by <see cref="VoiceFrame.Relay"/> and shared by every recipient, so
/// nothing may mutate them after they are queued.
/// </summary>
public sealed record LiveBinary(byte[] Bytes) : LiveOutbound;

internal sealed record PositionsFrame(
    [property: JsonPropertyName("peers")] IReadOnlyList<PeerPosition> Peers)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.Positions;
}

internal sealed record JoinedFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.Joined;
}

/// <summary>
/// Sent for a join the relay refuses. The client closes the socket on this rather than sitting
/// connected-but-never-joined, so it must carry enough to show a rider why.
/// </summary>
internal sealed record ErrorFrame(
    [property: JsonPropertyName("message")] string Message)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.Error;
}

internal sealed record LeftFrame(
    [property: JsonPropertyName("user")] Guid User)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.Left;
}

internal sealed record DestinationCandidateFrame(
    [property: JsonPropertyName("lat")] double Latitude,
    [property: JsonPropertyName("lon")] double Longitude,
    [property: JsonPropertyName("distanceM")] double? DistanceMetres,
    [property: JsonPropertyName("durationS")] double? DurationSeconds,
    [property: JsonPropertyName("name")] string? Name);

/// <summary>
/// A relayed destination offer. Three candidates means "vote on these"; one means "this won" —
/// the relay treats both identically and holds no round state of its own, so the convention is
/// the clients', and the single-candidate closing frame is what stops a convoy splitting across
/// two destinations.
/// </summary>
internal sealed record DestinationOfferFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("candidates")] IReadOnlyList<DestinationCandidateFrame> Candidates)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.DestinationOffer;
}

internal sealed record DestinationVoteFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("index")] int Index)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.DestinationVote;
}

/// <summary>
/// A circle arrival or departure. Server-originated only: a client cannot cause one by sending
/// it, which is why there is no inbound counterpart.
/// </summary>
internal sealed record PlaceEventFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("placeId")] long PlaceId,
    [property: JsonPropertyName("placeName")] string PlaceName,
    [property: JsonPropertyName("kind")] string Kind,
    [property: JsonPropertyName("ts")] long TimestampMs)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.PlaceEvent;
}

/// <summary>
/// A rider asking the convoy to stop, and where they were when they asked. Any member may send
/// one (owner decision, #632). The relay keeps none of them: a request is a nudge to whoever is
/// riding now, and the clients decide how long one stays on screen.
/// </summary>
internal sealed record BreakRequestFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("lat")] double Latitude,
    [property: JsonPropertyName("lon")] double Longitude)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.BreakRequest;
}

/// <summary>
/// The host's meeting point, or its removal. Only the convoy's owner may send one (owner
/// decision, #632). Unlike every other relayed frame the relay remembers the latest one per
/// convoy, because a pin is a standing instruction rather than an event: a rider who reconnects
/// after a tunnel must still be told where to regroup. See <see cref="LiveRelay.SetRegroupPin"/>.
///
/// A clear carries <c>clear: true</c> and no position, so a client never has to tell "no pin"
/// apart from a pin at 0,0.
/// </summary>
internal sealed record RegroupPinFrame(
    [property: JsonPropertyName("groupId")] Guid GroupId,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("lat")]
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] double? Latitude,
    [property: JsonPropertyName("lon")]
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] double? Longitude,
    [property: JsonPropertyName("label")]
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? Label,
    [property: JsonPropertyName("clear")] bool Clear)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => LiveFrameTypes.RegroupPin;
}

/// <summary>
/// A talker starting or stopping, as relayed to the rest of the convoy. Inbound the client sends
/// only <c>type</c> and <c>groupId</c>; the relay adds <c>user</c> from the connection.
/// </summary>
internal sealed record PttFrame(
    [property: JsonIgnore] string FrameType,
    [property: JsonPropertyName("user")] Guid User,
    [property: JsonPropertyName("groupId")] Guid GroupId)
{
    [JsonPropertyName("type")]
    [JsonPropertyOrder(-1)]
    public string Type => FrameType;
}

/// <summary>
/// The binary voice wire format (BACKEND_SPEC §11.3). The relay never decodes Opus: it checks the
/// envelope adds up and forwards the packet block byte for byte.
///
/// Up: <c>0x01</c> · 16-byte groupId · 1–6 × (u16 BE length · packet).
/// Down: <c>0x01</c> · 16-byte groupId · 16-byte sender id · the same packet block.
///
/// Ids are RFC 4122 big-endian (<c>bigEndian: true</c>), never <see cref="Guid.ToByteArray()"/>,
/// whose mixed-endian layout would disagree with every client on every id.
/// </summary>
internal static class VoiceFrame
{
    public const byte Version1 = 0x01;

    private const int GuidBytes = 16;
    private const int UpHeaderBytes = 1 + GuidBytes;

    /// <summary>
    /// The groupId and packet block of a well-formed upstream frame, or false for anything else:
    /// wrong version, oversized, no packets, more than <see cref="DetourLimits.MaxVoicePacketsPerFrame"/>,
    /// an empty packet, or lengths that do not add up exactly.
    /// </summary>
    public static bool TryParse(ReadOnlySpan<byte> frame, out Guid groupId, out ReadOnlySpan<byte> packets)
    {
        groupId = Guid.Empty;
        packets = default;

        if (frame.Length <= UpHeaderBytes
            || frame.Length > DetourLimits.MaxVoiceFrameBytes
            || frame[0] != Version1)
            return false;

        var block = frame[UpHeaderBytes..];
        var offset = 0;
        var count = 0;
        while (offset < block.Length)
        {
            if (++count > DetourLimits.MaxVoicePacketsPerFrame || block.Length - offset < 2)
                return false;

            var length = BinaryPrimitives.ReadUInt16BigEndian(block[offset..]);
            offset += 2;

            // RFC 6716 §3.1: an Opus packet is at least one byte (its TOC).
            if (length == 0 || length > block.Length - offset)
                return false;

            offset += length;
        }

        groupId = new Guid(frame.Slice(1, GuidBytes), bigEndian: true);
        packets = block;
        return true;
    }

    /// <summary>The downstream frame for <paramref name="packets"/>, built once per talker frame.</summary>
    public static byte[] Relay(Guid groupId, Guid senderId, ReadOnlySpan<byte> packets)
    {
        var bytes = new byte[1 + GuidBytes + GuidBytes + packets.Length];
        bytes[0] = Version1;
        groupId.TryWriteBytes(bytes.AsSpan(1, GuidBytes), bigEndian: true, out _);
        senderId.TryWriteBytes(bytes.AsSpan(1 + GuidBytes, GuidBytes), bigEndian: true, out _);
        packets.CopyTo(bytes.AsSpan(1 + GuidBytes + GuidBytes));
        return bytes;
    }
}

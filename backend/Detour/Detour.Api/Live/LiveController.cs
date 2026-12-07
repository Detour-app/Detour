using System.Buffers;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Detour.Api.Authentication;
using Detour.Api.Authorization;
using Detour.Domain;
using Detour.Domain.Groups;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Shared.Api.Middlewares;

namespace Detour.Api.Live;

/// <summary>
/// The live relay: one duplex connection per rider, carrying their position up and everyone
/// else's down.
///
/// One socket, many groups. A rider in a circle all day who also starts a convoy for a ride needs
/// both at once, so joining <em>adds</em> a membership rather than replacing one. Position frames
/// deliberately carry no group: a fix belongs to the rider, and the relay resolves who may see it
/// from their memberships. Everything that genuinely is convoy-scoped — destination offers and
/// votes — still names its group.
/// </summary>
[ApiController]
[Route("api/live")]
[Authorize(Policy = DetourPolicies.Rider)]
// The socket outlives the request that opened it. Without this the transaction middleware would
// hold a database transaction — and a pooled connection — open for the whole ride.
[SkipTransaction]
public class LiveController(
    ICurrentUser currentUser,
    LiveRelay relay,
    IServiceScopeFactory scopeFactory,
    ILogger<LiveController> logger) : ControllerBase
{
    /// <summary>
    /// Large enough for the biggest JSON frame the protocol defines, small enough that a hostile
    /// client cannot make the server allocate on demand. Anything longer is drained and dropped
    /// rather than buffered. Voice frames have their own, tighter bound
    /// (<see cref="DetourLimits.MaxVoiceFrameBytes"/>), checked after the read.
    /// </summary>
    private const int MaxFrameBytes = 32 * 1024;

    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);

    [HttpGet]
    [EndpointSummary("Open the live relay socket.")]
    [EndpointDescription(
        "Upgrades to a WebSocket carrying live positions, destination offers and votes, and "
        + "circle presence events. Authenticated with the same bearer token as the rest of the "
        + "API. Everything else keeps working when this cannot start: only live position and "
        + "voice go away.")]
    [ProducesResponseType(StatusCodes.Status400BadRequest)]
    public async Task Get(CancellationToken cancellationToken)
    {
        if (!HttpContext.WebSockets.IsWebSocketRequest)
        {
            Response.StatusCode = StatusCodes.Status400BadRequest;
            return;
        }

        var user = await currentUser.GetAsync(cancellationToken);
        using var socket = await HttpContext.WebSockets.AcceptWebSocketAsync();

        var connection = relay.Register(new LiveConnection(user.Id, socket));
        using var connectionClosed = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);

        var writer = connection.RunWriterAsync(JsonOptions, connectionClosed.Token);

        try
        {
            await ReadLoopAsync(socket, connection, connectionClosed.Token);
        }
        catch (OperationCanceledException)
        {
            // Shutdown, or the rider went away. Neither is an error worth logging.
        }
        catch (WebSocketException exception)
        {
            logger.LogDebug(exception, "Live socket for {UserId} ended abruptly", user.Id);
        }
        finally
        {
            relay.Unregister(connection);
            await connectionClosed.CancelAsync();
            await SwallowAsync(writer);
        }
    }

    private async Task ReadLoopAsync(
        WebSocket socket,
        LiveConnection connection,
        CancellationToken cancellationToken)
    {
        var buffer = ArrayPool<byte>.Shared.Rent(MaxFrameBytes);

        try
        {
            while (socket.State == WebSocketState.Open && !cancellationToken.IsCancellationRequested)
            {
                var frame = await ReadFrameAsync(socket, buffer, cancellationToken);
                if (frame is not { } read)
                    return;

                if (read.Length == 0)
                    continue;

                // Branch before decoding: a binary frame read as UTF-8 would just fail to parse
                // as JSON and vanish.
                if (read.Type == WebSocketMessageType.Binary)
                    HandleVoiceFrame(connection, buffer.AsSpan(0, read.Length));
                else
                    await DispatchAsync(
                        connection, Encoding.UTF8.GetString(buffer, 0, read.Length), cancellationToken);
            }
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
    }

    /// <summary>
    /// Reads one whole message into <paramref name="buffer"/>. Returns null once the peer closes,
    /// and a zero length for a message that was oversized or empty — an over-long frame is
    /// drained off the wire so the stream stays framed, then discarded.
    /// </summary>
    private static async Task<InboundFrame?> ReadFrameAsync(
        WebSocket socket,
        byte[] buffer,
        CancellationToken cancellationToken)
    {
        var length = 0;
        var oversized = false;
        var type = WebSocketMessageType.Text;

        while (true)
        {
            // Once the message is known to be too long, keep reading it into the front of the
            // buffer and throw the bytes away. Reading has to continue either way — a message left
            // half-consumed desynchronises the stream — but appending must not, and the offset is
            // what makes the difference: continuing to append would eventually ask for a
            // zero-length segment, which can never make progress and wedges this rider's read loop
            // for the rest of the ride while the relay still counts them as connected.
            var offset = oversized ? 0 : length;

            var result = await socket.ReceiveAsync(
                new ArraySegment<byte>(buffer, offset, buffer.Length - offset), cancellationToken);

            if (result.MessageType == WebSocketMessageType.Close)
                return null;

            type = result.MessageType;

            if (!oversized)
                length += result.Count;

            if (result.EndOfMessage)
                break;

            // A continuation with no room left: stop growing, keep draining.
            if (!oversized && length >= buffer.Length)
                oversized = true;
        }

        return new InboundFrame(type, oversized ? 0 : length);
    }

    private readonly record struct InboundFrame(WebSocketMessageType Type, int Length);

    /// <summary>
    /// Handles one frame in its own dependency-injection scope.
    ///
    /// Per message rather than per connection, because repositories and the database context are
    /// scoped: holding one for the life of a socket would pin a connection for an entire ride and
    /// serve every frame from a change tracker that only grows.
    /// </summary>
    private async Task DispatchAsync(
        LiveConnection connection,
        string frame,
        CancellationToken cancellationToken)
    {
        JsonElement root;
        try
        {
            using var document = JsonDocument.Parse(frame);
            root = document.RootElement.Clone();
        }
        catch (JsonException)
        {
            // A malformed frame is the client's problem. Dropping it keeps one bad message from
            // taking down a connection that is otherwise fine.
            return;
        }

        if (root.ValueKind != JsonValueKind.Object
            || !root.TryGetProperty("type", out var typeElement)
            || typeElement.ValueKind != JsonValueKind.String)
            return;

        // Checked after parsing but before any handler runs, so the budget guards the expensive
        // half — the database work a frame causes — rather than the cheap parse. A dropped frame
        // is silent: telling a flooding client which frames it lost is a second channel to flood.
        if (!connection.TryTakeInboundBudget())
            return;

        await using var scope = scopeFactory.CreateAsyncScope();

        switch (typeElement.GetString())
        {
            case LiveFrameTypes.Join:
                await HandleJoinAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.Location:
                await HandleLocationAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.DestinationOffer:
                await HandleOfferAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.DestinationVote:
                await HandleVoteAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.BreakRequest:
                await HandleBreakRequestAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.RegroupPin:
                await HandleRegroupPinAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.PttStart:
                await HandlePttStartAsync(scope.ServiceProvider, connection, root, cancellationToken);
                break;

            case LiveFrameTypes.PttEnd:
                HandlePttEnd(connection, root);
                break;

                // Anything else — including the retired JSON `ptt_audio` — is dropped, so a client
                // that sends it stays connected and everything else keeps working.
        }
    }

    private async Task HandleJoinAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        if (!TryReadGuid(frame, "groupId", out var groupId))
            return;

        var groups = services.GetRequiredService<IGroupRepository>();
        var membership = await groups.GetAcceptedMembershipAsync(groupId, connection.UserId, cancellationToken);

        if (membership is null)
        {
            // Answered the same way whether the group does not exist or the rider is simply not
            // in it — otherwise a socket becomes an oracle for enumerating group ids.
            connection.Enqueue(new LiveMessage(new ErrorFrame("Not a member of that group")));
            return;
        }

        connection.Join(groupId);

        // Opt-in is per socket, not per group: a client either can play binary voice or it can't.
        if (TryReadString(frame, "voice", out var voice) && voice == LiveFrameTypes.VoiceOpus1)
            connection.OptIntoVoice();

        connection.Enqueue(new LiveMessage(new JoinedFrame(groupId)));

        // A pin is a standing instruction, not an event: a rider joining late, or back from a
        // tunnel, has to learn where the convoy is regrouping without waiting for the host to drop
        // it again.
        if (relay.RegroupPinFor(groupId) is { } pin)
            connection.Enqueue(new LiveMessage(pin));
    }

    private static async Task HandleLocationAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        if (!TryReadDouble(frame, "lat", out var latitude) || !TryReadDouble(frame, "lon", out var longitude))
            return;

        var position = new LivePosition(
            latitude,
            longitude,
            TryReadDouble(frame, "accuracyM", out var accuracy) ? accuracy : null,
            TryReadDouble(frame, "headingDeg", out var heading) ? heading : null,
            TryReadDouble(frame, "speedKmh", out var speed) ? speed : null,
            TryReadInt64(frame, "ts", out var timestamp) ? timestamp : 0,
            TryReadString(frame, "veh", out var vehicle) ? vehicle : null);

        // Identity comes off the connection rather than out of the database: it was established
        // by the token at upgrade time and cannot change while the socket is open, so re-reading
        // the row per position would be a third query on the hottest path in the relay for an
        // answer that is already known.
        var locations = services.GetRequiredService<ILiveLocationService>();
        await locations.IngestAsync(
            new LiveRider(connection.UserId),
            position,
            LivePositionSource.Socket,
            cancellationToken);
    }

    private async Task HandleOfferAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        var group = await RequireGroupAsync(
            services, connection, frame, kind => kind.AllowsDestinationVote, cancellationToken);
        if (group is null)
            return;

        if (!frame.TryGetProperty("candidates", out var candidatesElement)
            || candidatesElement.ValueKind != JsonValueKind.Array)
            return;

        var candidates = new List<DestinationCandidateFrame>();
        foreach (var element in candidatesElement.EnumerateArray())
        {
            var candidate = ReadCandidate(element);

            // One invalid candidate voids the whole frame rather than silently relaying a shorter
            // list: a rider must never vote on a sheet that is missing an option their peers can
            // see, because the tally would then differ between devices.
            if (candidate is null)
                return;

            candidates.Add(candidate);
        }

        if (candidates.Count is 0 || candidates.Count > DetourLimits.MaxDestinationCandidates)
            return;

        relay.PublishToGroup(
            await AcceptedMemberIdsAsync(services, group.Id, connection.UserId, cancellationToken),
            group.Id,
            new DestinationOfferFrame(group.Id, connection.UserId, candidates));
    }

    private async Task HandleVoteAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        var group = await RequireGroupAsync(
            services, connection, frame, kind => kind.AllowsDestinationVote, cancellationToken);
        if (group is null)
            return;

        // Anything outside the sheet is dropped rather than relayed as a vote for a candidate that
        // was never offered.
        if (!TryReadInt32(frame, "index", out var index)
            || index < 0
            || index >= DetourLimits.MaxDestinationCandidates)
            return;

        relay.PublishToGroup(
            await AcceptedMemberIdsAsync(services, group.Id, connection.UserId, cancellationToken),
            group.Id,
            new DestinationVoteFrame(group.Id, connection.UserId, index));
    }

    private async Task HandleBreakRequestAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        var group = await RequireGroupAsync(
            services, connection, frame, kind => kind.AllowsBreakAndRegroup, cancellationToken);
        if (group is null)
            return;

        if (!TryReadDouble(frame, "lat", out var latitude)
            || !TryReadDouble(frame, "lon", out var longitude)
            || !GeoPoint.IsValid(latitude, longitude))
            return;

        relay.PublishToGroup(
            await AcceptedMemberIdsAsync(services, group.Id, connection.UserId, cancellationToken),
            group.Id,
            new BreakRequestFrame(group.Id, connection.UserId, latitude, longitude));
    }

    private async Task HandleRegroupPinAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        var group = await RequireGroupAsync(
            services, connection, frame, kind => kind.AllowsBreakAndRegroup, cancellationToken);

        // Host only (owner decision, #632). Refused by dropping, like every other frame a rider may
        // not send: an `error` frame is what a client closes its socket on, and a member tapping
        // the wrong button must not lose the ride.
        if (group is null || group.OwnerId != connection.UserId)
            return;

        var pin = ReadRegroupPin(frame, group.Id, connection.UserId);
        if (pin is null)
            return;

        relay.SetRegroupPin(pin);
        relay.PublishToGroup(
            await AcceptedMemberIdsAsync(services, group.Id, connection.UserId, cancellationToken),
            group.Id,
            pin);
    }

    /// <summary>
    /// Opens a talk session: one database check here, none per voice frame after it. Everything
    /// refused — a circle, a non-member, a socket that never opted into voice — is dropped rather
    /// than answered with <c>error</c>, which a client closes its socket on. The non-opted-in case
    /// matters in the field: the shipped iOS app has a talk button that sends <c>ptt_start</c>
    /// with no audio behind it.
    /// </summary>
    private async Task HandlePttStartAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        CancellationToken cancellationToken)
    {
        if (!connection.VoiceOptIn)
            return;

        var group = await RequireGroupAsync(
            services, connection, frame, kind => kind.AllowsVoice, cancellationToken);
        if (group is null)
            return;

        var members = group.Members.Where(m => m.IsAccepted).Select(m => m.UserId).ToHashSet();
        relay.StartTalk(connection, new TalkSession(group.Id, members));
    }

    private void HandlePttEnd(LiveConnection connection, JsonElement frame)
    {
        if (TryReadGuid(frame, "groupId", out var groupId))
            relay.EndTalk(connection, groupId);
    }

    /// <summary>
    /// Forwards one binary voice frame to the talker's open session. No database work and no
    /// logging, per frame or otherwise: anything malformed, over budget, or for a convoy the
    /// socket is not talking in is dropped silently and the socket stays open. Nothing is stored.
    /// </summary>
    private void HandleVoiceFrame(LiveConnection connection, ReadOnlySpan<byte> frame)
    {
        if (!connection.TryTakeVoiceBudget()
            || connection.Talk is not { } session
            || !VoiceFrame.TryParse(frame, out var groupId, out var packets)
            || groupId != session.GroupId)
            return;

        relay.PublishVoice(
            connection.UserId, session, VoiceFrame.Relay(groupId, connection.UserId, packets));
    }

    /// <summary>
    /// Resolves the group a convoy-scoped frame names, or null if it is not one this rider may send
    /// that frame to — <paramref name="allows"/> is the kind's gate for it (§6.5 of
    /// <c>docs/CIRCLES_AND_CONVOYS.md</c>). Re-checked per frame rather than trusted from join
    /// time: a membership can be revoked while a socket is open, and the join set alone would keep
    /// relaying until the sweep caught up.
    /// </summary>
    private static async Task<Group?> RequireGroupAsync(
        IServiceProvider services,
        LiveConnection connection,
        JsonElement frame,
        Func<GroupKind, bool> allows,
        CancellationToken cancellationToken)
    {
        if (!TryReadGuid(frame, "groupId", out var groupId) || !connection.IsJoinedTo(groupId))
            return null;

        var groups = services.GetRequiredService<IGroupRepository>();
        var group = await groups.GetWithMembersAsync(groupId, cancellationToken);

        if (group is null
            || !allows(group.Kind)
            || !group.IsAcceptedMember(connection.UserId))
            return null;

        return group;
    }

    private static async Task<IReadOnlyCollection<Guid>> AcceptedMemberIdsAsync(
        IServiceProvider services,
        Guid groupId,
        Guid excludeUserId,
        CancellationToken cancellationToken)
    {
        var groups = services.GetRequiredService<IGroupRepository>();
        var ids = await groups.GetAcceptedMemberIdsAsync(groupId, cancellationToken);
        return [.. ids.Where(id => id != excludeUserId)];
    }

    private static DestinationCandidateFrame? ReadCandidate(JsonElement element)
    {
        if (element.ValueKind != JsonValueKind.Object
            || !TryReadDouble(element, "lat", out var latitude)
            || !TryReadDouble(element, "lon", out var longitude)
            || !GeoPoint.IsValid(latitude, longitude))
            return null;

        var name = element.TryGetProperty("name", out var nameElement)
                   && nameElement.ValueKind == JsonValueKind.String
            ? nameElement.GetString()
            : null;

        if (name is not null && name.Length > DetourLimits.DestinationNameMaxLength)
            return null;

        return new DestinationCandidateFrame(
            latitude,
            longitude,
            TryReadDouble(element, "distanceM", out var distance) ? distance : null,
            TryReadDouble(element, "durationS", out var duration) ? duration : null,
            name);
    }

    /// <summary>
    /// A set needs a valid position and at most a short label; a clear needs nothing else. Anything
    /// in between is dropped rather than guessed at — relaying a pin with no usable position would
    /// leave every rider routing somewhere different.
    /// </summary>
    private static RegroupPinFrame? ReadRegroupPin(JsonElement frame, Guid groupId, Guid hostId)
    {
        if (frame.TryGetProperty("clear", out var clear) && clear.ValueKind == JsonValueKind.True)
            return new RegroupPinFrame(groupId, hostId, null, null, null, Clear: true);

        if (!TryReadDouble(frame, "lat", out var latitude)
            || !TryReadDouble(frame, "lon", out var longitude)
            || !GeoPoint.IsValid(latitude, longitude))
            return null;

        string? label = null;
        if (TryReadString(frame, "label", out var raw) && raw.Trim().Length > 0)
            label = raw.Trim();

        if (label is not null && label.Length > DetourLimits.RegroupPinLabelMaxLength)
            return null;

        return new RegroupPinFrame(groupId, hostId, latitude, longitude, label, Clear: false);
    }

    private static bool TryReadGuid(JsonElement element, string name, out Guid value)
    {
        value = Guid.Empty;
        return element.TryGetProperty(name, out var property)
               && property.ValueKind == JsonValueKind.String
               && Guid.TryParse(property.GetString(), out value);
    }

    private static bool TryReadDouble(JsonElement element, string name, out double value)
    {
        value = 0;
        return element.TryGetProperty(name, out var property)
               && property.ValueKind == JsonValueKind.Number
               && property.TryGetDouble(out value)
               && double.IsFinite(value);
    }

    private static bool TryReadInt64(JsonElement element, string name, out long value)
    {
        value = 0;
        return element.TryGetProperty(name, out var property)
               && property.ValueKind == JsonValueKind.Number
               && property.TryGetInt64(out value);
    }

    private static bool TryReadInt32(JsonElement element, string name, out int value)
    {
        value = 0;
        return element.TryGetProperty(name, out var property)
               && property.ValueKind == JsonValueKind.Number
               && property.TryGetInt32(out value);
    }

    private static bool TryReadString(JsonElement element, string name, out string value)
    {
        value = "";
        if (!element.TryGetProperty(name, out var property) || property.ValueKind != JsonValueKind.String)
            return false;
        value = property.GetString() ?? "";
        return true;
    }

    private static async Task SwallowAsync(Task task)
    {
        try
        {
            await task;
        }
        catch (Exception exception) when (exception is OperationCanceledException or WebSocketException
                                              or ObjectDisposedException)
        {
            // The writer losing its socket is the normal way this ends.
        }
    }
}

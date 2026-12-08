using System.Collections.Concurrent;
using System.Net.WebSockets;

namespace Detour.Api.Live;

/// <summary>
/// The registry of open live connections, and the only thing that writes to them.
///
/// Singleton by necessity: a connection outlives the request that opened it, and a frame raised
/// while handling one rider's request has to reach a socket opened by another's.
/// </summary>
public interface ILiveRelay
{
    /// <summary>Riders currently holding a socket. The sweep's work list.</summary>
    IReadOnlyCollection<Guid> ConnectedUserIds { get; }

    /// <summary>
    /// Delivers a circle presence event to every accepted member that is currently connected.
    /// Callers outside this namespace get this narrow surface rather than the frame types, so a
    /// service cannot accidentally invent a new wire message.
    /// </summary>
    /// <returns>
    /// The recipients the frame actually reached. That is narrower than "currently connected":
    /// a rider holding a socket for some other group is connected and still gets nothing here,
    /// because <see cref="LiveRelay.PublishToGroup"/> only writes to a connection joined to
    /// <paramref name="groupId"/>. Callers that fall back to another transport must subtract
    /// this, not <see cref="ConnectedUserIds"/> — see <c>CircleService.RecordEventAsync</c>.
    /// </returns>
    IReadOnlyCollection<Guid> PublishPlaceEvent(
        IEnumerable<Guid> recipientUserIds,
        Guid groupId,
        Guid riderId,
        long placeId,
        string placeName,
        string kind,
        long timestampMs);

    /// <summary>
    /// Drops one rider's membership of one group, closing their socket only if that leaves them
    /// with nothing else joined. Called when a membership is revoked out from under a live
    /// connection.
    /// </summary>
    Task EvictAsync(Guid userId, Guid groupId, CancellationToken cancellationToken);

    /// <summary>
    /// Forgets a convoy's regroup pin. Called when the convoy ends, so a new convoy can never be
    /// told to meet at a place a finished one picked.
    /// </summary>
    void ClearRegroupPin(Guid groupId);
}

public sealed class LiveRelay(ILogger<LiveRelay> logger) : ILiveRelay
{
    /// <summary>
    /// One connection per rider. Spec §11 requires a second connection to close the first rather
    /// than leave a ghost receiving forever; keying on the rider rather than on (rider, group)
    /// makes that the only possible outcome instead of a rule to remember.
    /// </summary>
    private readonly ConcurrentDictionary<Guid, LiveConnection> _connections = new();

    /// <summary>
    /// The latest regroup pin per convoy — the one piece of convoy state the relay holds. In memory
    /// on purpose: a pin is only worth anything to riders who are riding now, and a restart losing
    /// it costs the host one tap.
    /// </summary>
    private readonly ConcurrentDictionary<Guid, RegroupPinFrame> _regroupPins = new();

    public IReadOnlyCollection<Guid> ConnectedUserIds => [.. _connections.Keys];

    /// <summary>Groups one rider's socket currently holds, or nothing if they are not connected.</summary>
    public IReadOnlyCollection<Guid> GroupsFor(Guid userId) =>
        _connections.TryGetValue(userId, out var connection) ? connection.Groups : [];

    /// <summary>
    /// Registers <paramref name="connection"/>, evicting whatever that rider had open. The
    /// eviction is deliberately not awaited on the caller's critical path — a peer that has
    /// stopped reading must not be able to stall the reconnect that replaced it.
    /// </summary>
    public LiveConnection Register(LiveConnection connection)
    {
        if (_connections.TryRemove(connection.UserId, out var previous))
        {
            logger.LogDebug("Replacing live connection for {UserId}", connection.UserId);

            // Ended here rather than left to the old socket's Unregister, which returns early for
            // a superseded connection and may in any case run after the new socket has started
            // talking — a late ptt_end would then silence a live talker on every peer.
            EndTalk(previous);
            _ = CloseQuietlyAsync(previous, "replaced by a newer connection");
        }

        _connections[connection.UserId] = connection;
        return connection;
    }

    /// <summary>
    /// Removes <paramref name="connection"/> and, if it was still the rider's current one, tells
    /// everyone who shared a group with it that the rider is gone.
    ///
    /// The recipient set is computed from the connections themselves rather than from the
    /// database: teardown runs on a dropped socket, often while the process is shutting down or
    /// the network is already gone, and a query there would be both slow and liable to fail at
    /// the worst moment. Anyone not currently connected has nothing to be told.
    /// </summary>
    public void Unregister(LiveConnection connection)
    {
        // Only if it is still the current one — a fast reconnect may already have replaced it,
        // and this teardown must not evict the connection that superseded it.
        var wasCurrent =
            _connections.TryRemove(new KeyValuePair<Guid, LiveConnection>(connection.UserId, connection));

        connection.CompleteOutbound();

        // Before the wasCurrent check: a socket that drops mid-talk must end its session for the
        // listeners whether or not it was still the rider's current one.
        EndTalk(connection);

        // A superseded socket's rider is still here, on the connection that replaced it. Telling
        // peers they left would drop their marker until the next fix (#966). An evicted socket was
        // already removed too, and holds no groups by then, so it never sent one either.
        if (!wasCurrent)
            return;

        var groups = connection.Groups;
        if (groups.Count == 0)
            return;

        var frame = new LiveMessage(new LeftFrame(connection.UserId));
        foreach (var peer in _connections.Values)
        {
            if (peer.UserId != connection.UserId && groups.Any(peer.IsJoinedTo))
                peer.Enqueue(frame);
        }
    }

    /// <summary>
    /// Queues one peer's position for every recipient that currently holds a socket. Recipients
    /// who are offline are simply skipped: a position is a live view, never a message to store
    /// and deliver later.
    /// </summary>
    public void PublishPosition(IEnumerable<Guid> recipientUserIds, PeerPosition position)
    {
        foreach (var userId in recipientUserIds)
        {
            if (_connections.TryGetValue(userId, out var connection))
                connection.Enqueue(position);
        }
    }

    /// <summary>
    /// Queues a frame for every recipient joined to <paramref name="groupId"/>. The join check is
    /// the second half of the privacy gate: accepted membership says a rider <em>may</em> receive
    /// a group's traffic, and this says they actually asked to.
    /// </summary>
    /// <summary>Writes <paramref name="payload"/> to each recipient joined to
    ///  <paramref name="groupId"/>, and reports which those were.</summary>
    public IReadOnlyCollection<Guid> PublishToGroup(
        IEnumerable<Guid> recipientUserIds, Guid groupId, object payload)
    {
        var frame = new LiveMessage(payload);
        var delivered = new List<Guid>();
        foreach (var userId in recipientUserIds)
        {
            if (_connections.TryGetValue(userId, out var connection) && connection.IsJoinedTo(groupId))
            {
                connection.Enqueue(frame);
                delivered.Add(userId);
            }
        }

        return delivered;
    }

    public IReadOnlyCollection<Guid> PublishPlaceEvent(
        IEnumerable<Guid> recipientUserIds,
        Guid groupId,
        Guid riderId,
        long placeId,
        string placeName,
        string kind,
        long timestampMs) =>
        PublishToGroup(
            recipientUserIds,
            groupId,
            new PlaceEventFrame(groupId, riderId, placeId, placeName, kind, timestampMs));

    public Task EvictAsync(Guid userId, Guid groupId, CancellationToken cancellationToken)
    {
        if (!_connections.TryGetValue(userId, out var connection))
            return Task.CompletedTask;

        // Dropping the membership and de-registering are synchronous, so traffic stops before this
        // returns — which is the part callers actually depend on. Only the close frame is left to
        // finish on its own, for the same reason a replaced connection is closed off-path: a
        // socket whose send buffer has filled must not stall the request that evicted it.
        // Part before ending the talk: a ptt_start racing this re-checks the join after opening its
        // session, so whichever runs second sees the other and the session cannot outlive the
        // membership.
        var stillJoinedElsewhere = connection.Part(groupId);
        EndTalk(connection, groupId);

        if (stillJoinedElsewhere)
            return Task.CompletedTask;

        _connections.TryRemove(new KeyValuePair<Guid, LiveConnection>(userId, connection));
        _ = CloseQuietlyAsync(connection, "membership revoked");
        return Task.CompletedTask;
    }

    /// <summary>
    /// Opens a talk session on <paramref name="talker"/> and tells the session's opted-in members.
    /// A session the talker already held for another convoy is ended first, so listeners never see
    /// one rider talking in two places.
    /// </summary>
    internal void StartTalk(LiveConnection talker, TalkSession session)
    {
        var previous = talker.StartTalk(session);
        if (previous is not null && previous.GroupId != session.GroupId)
            AnnounceTalk(talker.UserId, previous, LiveFrameTypes.PttEnd);

        // The join may have been dropped, or the socket replaced by a reconnect, while the
        // membership query ran. Evict and Register both detach first and end second, so
        // re-checking here after opening closes that window from this side.
        if (!talker.IsJoinedTo(session.GroupId)
            || !_connections.TryGetValue(talker.UserId, out var current)
            || current != talker)
        {
            // Cleared without a ptt_end: this start was never announced, and a stray ptt_end from
            // a replaced socket would silence the rider's new one if it is already talking.
            talker.EndTalk(session.GroupId);
            return;
        }

        AnnounceTalk(talker.UserId, session, LiveFrameTypes.PttStart);
    }

    /// <summary>
    /// Ends <paramref name="talker"/>'s session — only the one for <paramref name="groupId"/>, when
    /// given — and tells its opted-in members. A no-op if there is none, so every teardown path can
    /// call it.
    /// </summary>
    internal void EndTalk(LiveConnection talker, Guid? groupId = null)
    {
        if (talker.EndTalk(groupId) is { } ended)
            AnnounceTalk(talker.UserId, ended, LiveFrameTypes.PttEnd);
    }

    /// <summary>
    /// Forwards one validated voice frame to the session's members that are connected, joined to
    /// its convoy, opted into voice, and not the talker. Never goes through
    /// <see cref="PublishToGroup"/>, which would wrap the bytes in JSON.
    /// </summary>
    internal void PublishVoice(Guid talkerId, TalkSession session, byte[] frame)
    {
        var outbound = new LiveBinary(frame);
        foreach (var listener in VoiceListeners(talkerId, session))
            listener.Enqueue(outbound);
    }

    private void AnnounceTalk(Guid talkerId, TalkSession session, string frameType)
    {
        var frame = new LiveMessage(new PttFrame(frameType, talkerId, session.GroupId));
        foreach (var listener in VoiceListeners(talkerId, session))
            listener.Enqueue(frame);
    }

    private IEnumerable<LiveConnection> VoiceListeners(Guid talkerId, TalkSession session)
    {
        foreach (var userId in session.MemberIds)
        {
            if (userId != talkerId
                && _connections.TryGetValue(userId, out var connection)
                && connection.VoiceOptIn
                && connection.IsJoinedTo(session.GroupId))
                yield return connection;
        }
    }

    /// <summary>
    /// Records <paramref name="pin"/> as its convoy's current meeting point, replacing whatever was
    /// there, or forgets it for a clear. The caller has already checked the sender is the host.
    /// </summary>
    internal void SetRegroupPin(RegroupPinFrame pin)
    {
        if (pin.Clear)
            _regroupPins.TryRemove(pin.GroupId, out _);
        else
            _regroupPins[pin.GroupId] = pin;
    }

    /// <summary>The pin a rider joining <paramref name="groupId"/> should be told about, if any.</summary>
    internal RegroupPinFrame? RegroupPinFor(Guid groupId) =>
        _regroupPins.TryGetValue(groupId, out var pin) ? pin : null;

    public void ClearRegroupPin(Guid groupId) => _regroupPins.TryRemove(groupId, out _);

    private async Task CloseQuietlyAsync(LiveConnection connection, string reason)
    {
        try
        {
            await connection.CloseAsync(reason, CancellationToken.None).ConfigureAwait(false);
        }
        catch (Exception exception) when (exception is WebSocketException or OperationCanceledException
                                              or ObjectDisposedException)
        {
            logger.LogDebug(exception, "Closing live connection for {UserId} failed", connection.UserId);
        }
    }
}

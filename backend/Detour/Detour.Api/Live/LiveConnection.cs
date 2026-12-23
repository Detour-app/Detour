using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;

namespace Detour.Api.Live;

/// <summary>
/// One rider's open socket, and everything the relay needs to route to it.
///
/// A rider gets exactly one of these at a time — see <see cref="LiveRelay"/> for why a second
/// connection evicts the first rather than running alongside it. Group membership is held here
/// rather than looked up per frame so that a rider who is joined to a convoy and three circles
/// costs one set lookup on the hot path instead of four database round trips.
/// </summary>
public sealed class LiveConnection(Guid userId, WebSocket socket)
{
    /// <summary>
    /// Deep enough that it is only ever reached by a socket that has stopped draining entirely.
    /// Positions coalesce in <see cref="RunWriterAsync"/>, so a healthy connection holds a
    /// handful of items even mid-convoy.
    /// ponytail: DropOldest is right for positions (a stale fix is worthless) and merely
    /// survivable for votes. A rider would have to stall ~28s at eight peers to evict one, which
    /// is past the keep-alive timeout — the socket is already dead by then. Split the channel by
    /// priority if that ever stops being true. Voice adds about ten frames a second per talker,
    /// which a draining socket clears as fast as it arrives.
    /// </summary>
    private readonly Channel<LiveOutbound> _outbound = Channel.CreateBounded<LiveOutbound>(
        new BoundedChannelOptions(256)
        {
            FullMode = BoundedChannelFullMode.DropOldest,
            SingleReader = true,
            SingleWriter = false,
        });

    private readonly ConcurrentDictionary<Guid, byte> _groups = new();

    /// <summary>
    /// Inbound budget, in frames.
    ///
    /// Every position frame costs database work — the sender's memberships have to be read to
    /// know who may see it — so an unthrottled socket turns one client into thousands of queries
    /// a second, whether it is hostile or merely looping on a bug. A rider sends one position
    /// every two seconds and a handful of votes per ride, so the honest ceiling is far below this;
    /// the headroom is for a reconnect burst replaying joins, not for a steady stream.
    /// </summary>
    private readonly TokenBucket _inbound = new(burst: 40, perSecond: 20);

    /// <summary>
    /// Voice's own budget, so a talker can never starve their own position frames. A talker sends
    /// about ten frames a second; the burst covers a jittery uplink delivering a backlog at once.
    /// Drops are silent, like the JSON budget, and never logged (owner decision 2A).
    /// </summary>
    private readonly TokenBucket _voice = new(burst: 30, perSecond: 15);

    private TalkSession? _talk;

    public Guid UserId { get; } = userId;

    /// <summary>Groups this socket has successfully joined. Joining adds; it never replaces.</summary>
    public IReadOnlyCollection<Guid> Groups => [.. _groups.Keys];

    public bool IsJoinedTo(Guid groupId) => _groups.ContainsKey(groupId);

    public void Join(Guid groupId) => _groups.TryAdd(groupId, 0);

    /// <summary>
    /// Drops one membership. Returns whether the socket still holds any other, which is what
    /// decides between evicting a rider from one group and closing their connection outright —
    /// a membership revoked in one circle must not silently kill a convoy they are still
    /// legitimately in.
    /// </summary>
    public bool Part(Guid groupId)
    {
        _groups.TryRemove(groupId, out _);
        return !_groups.IsEmpty;
    }

    /// <summary>Takes one JSON frame from the inbound budget. See <see cref="TokenBucket.TryTake"/>.</summary>
    public bool TryTakeInboundBudget() => _inbound.TryTake();

    /// <summary>Takes one binary voice frame from the voice budget. False means drop it, silently.</summary>
    public bool TryTakeVoiceBudget() => _voice.TryTake();

    /// <summary>
    /// Whether any <c>join</c> on this socket carried <c>"voice":"opus1"</c>. Sticky for the
    /// socket's life, like its joins. Without it the connection gets no voice traffic at all: the
    /// shipped iOS client throws on a binary frame, and an old Android build would show a rider
    /// talking with no sound.
    /// </summary>
    public bool VoiceOptIn => Volatile.Read(ref _voiceOptIn) != 0;

    private int _voiceOptIn;

    public void OptIntoVoice() => Volatile.Write(ref _voiceOptIn, 1);

    /// <summary>The talk session this socket holds open, if any. At most one at a time.</summary>
    public TalkSession? Talk => Volatile.Read(ref _talk);

    /// <summary>Opens <paramref name="session"/>, returning the one it replaced, if any.</summary>
    public TalkSession? StartTalk(TalkSession session) => Interlocked.Exchange(ref _talk, session);

    /// <summary>
    /// Closes the talk session — only if it is for <paramref name="groupId"/>, when one is given —
    /// and returns it, so exactly one caller gets to announce its end however many race to.
    /// </summary>
    public TalkSession? EndTalk(Guid? groupId = null)
    {
        while (true)
        {
            var current = Volatile.Read(ref _talk);
            if (current is null || (groupId is { } id && current.GroupId != id))
                return null;

            if (Interlocked.CompareExchange(ref _talk, null, current) == current)
                return current;
        }
    }

    public void Enqueue(LiveOutbound frame) => _outbound.Writer.TryWrite(frame);

    public void CompleteOutbound() => _outbound.Writer.TryComplete();

    /// <summary>
    /// Drains the outbound queue to the socket, merging runs of position updates into a single
    /// <c>positions</c> frame.
    ///
    /// The merge is what makes a convoy cheap: eight riders otherwise means seven separate frames
    /// — seven TCP segments, seven radio wake-ups — per round, and batching them cuts both the
    /// bytes (one envelope, one <c>type</c>) and, more importantly on a phone, the packet count.
    /// It costs nothing when idle: with one position queued the batch is one position, written
    /// immediately. Coalescing only kicks in when frames arrive faster than the socket drains,
    /// which is exactly when it should.
    ///
    /// Runs are merged, not the whole drain: a <c>left</c> between two positions still separates
    /// them, so a peer cannot be removed and then resurrected by a fix that was already in
    /// flight behind it.
    /// </summary>
    public async Task RunWriterAsync(JsonSerializerOptions jsonOptions, CancellationToken cancellationToken)
    {
        var pending = new List<PeerPosition>();

        while (await _outbound.Reader.WaitToReadAsync(cancellationToken).ConfigureAwait(false))
        {
            while (_outbound.Reader.TryRead(out var frame))
            {
                switch (frame)
                {
                    case PeerPosition position:
                        // Last fix wins: an older one for the same peer is not worth a byte.
                        // Ids, so two fixes from one rider always collapse. This compared handles
                        // until #133, and an ordinal compare on a value the database stores as
                        // citext could see one rider's two spellings as two riders.
                        pending.RemoveAll(p => p.User == position.User);
                        pending.Add(position);
                        break;

                    case LiveMessage message:
                        await FlushPositionsAsync(pending, jsonOptions, cancellationToken).ConfigureAwait(false);
                        await SendAsync(message.Payload, jsonOptions, cancellationToken).ConfigureAwait(false);
                        break;

                    // Never merged with anything, and it flushes positions ahead of itself so the
                    // queue order a client sees is the order frames were enqueued.
                    case LiveBinary binary:
                        await FlushPositionsAsync(pending, jsonOptions, cancellationToken).ConfigureAwait(false);
                        await SendBinaryAsync(binary.Bytes, cancellationToken).ConfigureAwait(false);
                        break;
                }
            }

            await FlushPositionsAsync(pending, jsonOptions, cancellationToken).ConfigureAwait(false);
        }
    }

    private async Task FlushPositionsAsync(
        List<PeerPosition> pending,
        JsonSerializerOptions jsonOptions,
        CancellationToken cancellationToken)
    {
        if (pending.Count == 0)
            return;

        var frame = new PositionsFrame([.. pending]);
        pending.Clear();
        await SendAsync(frame, jsonOptions, cancellationToken).ConfigureAwait(false);
    }

    private async Task SendAsync(object payload, JsonSerializerOptions jsonOptions, CancellationToken cancellationToken)
    {
        if (socket.State != WebSocketState.Open)
            return;

        var json = JsonSerializer.Serialize(payload, payload.GetType(), jsonOptions);
        var bytes = Encoding.UTF8.GetBytes(json);
        await socket.SendAsync(bytes, WebSocketMessageType.Text, endOfMessage: true, cancellationToken)
            .ConfigureAwait(false);
    }

    private async Task SendBinaryAsync(byte[] bytes, CancellationToken cancellationToken)
    {
        if (socket.State != WebSocketState.Open)
            return;

        await socket.SendAsync(bytes, WebSocketMessageType.Binary, endOfMessage: true, cancellationToken)
            .ConfigureAwait(false);
    }

    /// <summary>
    /// Sends the close frame and returns, without waiting for the peer to send one back.
    ///
    /// <c>CloseOutputAsync</c> rather than <c>CloseAsync</c> deliberately: the full handshake
    /// blocks until the other end replies, and eviction is driven from inside a request — a rider
    /// leaving a group would otherwise hang their own HTTP call until the socket being evicted got
    /// around to answering, which a backgrounded or dead phone may never do. Half-closing is
    /// enough: the read loop sees it, unregisters, and disposes.
    /// </summary>
    public async Task CloseAsync(string reason, CancellationToken cancellationToken)
    {
        CompleteOutbound();

        if (socket.State is not (WebSocketState.Open or WebSocketState.CloseReceived))
            return;

        try
        {
            await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, reason, cancellationToken)
                .ConfigureAwait(false);
        }
        catch (Exception exception) when (exception is WebSocketException or ObjectDisposedException
                                              or OperationCanceledException)
        {
            // The peer is already gone. Nothing to tell it, and nothing here that a caller can act on.
        }
    }
}

/// <summary>
/// One open push-to-talk: the convoy it is for, and its accepted members as read once when it
/// started. Voice frames route on this snapshot so they cost no database work; a member removed
/// mid-talk still stops hearing at once, because delivery also requires them to be joined.
/// </summary>
public sealed record TalkSession(Guid GroupId, IReadOnlyCollection<Guid> MemberIds);

/// <summary>A token bucket over a monotonic clock. Thread-safe.</summary>
internal sealed class TokenBucket(int burst, double perSecond)
{
    private readonly Lock _lock = new();
    private double _tokens = burst;
    private long _stampMs = Environment.TickCount64;

    /// <summary>
    /// Takes one token, refilling for the time since the last call. False means this frame is
    /// dropped — not that the connection is closed. Dropping is the right answer here: a position
    /// is worthless a moment later anyway, and closing on a burst would punish a rider whose phone
    /// woke up and replayed its joins.
    /// </summary>
    public bool TryTake()
    {
        lock (_lock)
        {
            var now = Environment.TickCount64;
            // Monotonic and immune to a clock change mid-ride, which a wall clock is not.
            var elapsedMs = Math.Max(0, now - _stampMs);
            _stampMs = now;

            _tokens = Math.Min(burst, _tokens + elapsedMs * perSecond / 1000d);

            if (_tokens < 1)
                return false;

            _tokens -= 1;
            return true;
        }
    }
}

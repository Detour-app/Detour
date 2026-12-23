using System.Net;
using System.Net.Http.Json;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Detour.Api.Live;
using Detour.InfraTests.Database;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;

namespace Detour.InfraTests.Api;

/// <summary>
/// The live relay end to end: real HTTP pipeline, real bearer validation against realm-shaped
/// tokens, real Postgres membership.
///
/// These exist because everything worth getting wrong about a relay is at a seam — the upgrade is
/// authenticated by the same middleware as the REST surface, the fan-out is decided by rows in
/// the database, and the privacy gate is the join. A unit test over the registry cannot reach any
/// of that.
/// </summary>
[Collection(PostgresCollection.Name)]
public class LiveEndpointTests(PostgresFixture postgres) : IAsyncLifetime
{
    private DetourApiFactory _factory = null!;

    public Task InitializeAsync()
    {
        _factory = new DetourApiFactory(postgres);
        return Task.CompletedTask;
    }

    public Task DisposeAsync() => _factory.DisposeAsync().AsTask();

    [Fact]
    public async Task An_unauthenticated_upgrade_is_refused()
    {
        var client = _factory.Server.CreateWebSocketClient();

        var attempt = async () => await client.ConnectAsync(LiveUri(), CancellationToken.None);

        // The socket is behind the same policy as every other endpoint. If this ever starts
        // succeeding, the relay has become an unauthenticated firehose of riders' positions.
        await attempt.Should().ThrowAsync<Exception>();
    }

    [Fact]
    public async Task A_token_signed_by_a_stranger_is_refused()
    {
        var client = _factory.Server.CreateWebSocketClient();
        client.ConfigureRequest = request =>
            request.Headers["Authorization"] = $"Bearer {_factory.IssueForeignToken("subject-x", "mallory")}";

        var attempt = async () => await client.ConnectAsync(LiveUri(), CancellationToken.None);

        await attempt.Should().ThrowAsync<Exception>();
    }

    [Fact]
    public async Task A_plain_request_to_the_live_route_is_a_bad_request()
    {
        var rider = await _factory.SignInAsync();

        var response = await rider.GetAsync("/api/live");

        response.StatusCode.Should().Be(HttpStatusCode.BadRequest);
    }

    [Fact]
    public async Task Joining_a_group_you_belong_to_is_acknowledged()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var socket = await ConnectAsync(alex);
        await socket.SendAsync(new { type = "join", groupId = convoy });

        var frame = await socket.ReceiveAsync();
        frame.GetProperty("type").GetString().Should().Be("joined");
        frame.GetProperty("groupId").GetGuid().Should().Be(convoy);
    }

    [Fact]
    public async Task Joining_a_group_you_do_not_belong_to_is_refused_the_same_way_as_one_that_does_not_exist()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var chris = await _factory.SignInAsync();

        // A convoy alex is not in, and an id that is nothing at all.
        var strangers = await ConvoyOf(blake, alex, acceptInvite: false);

        using var socket = await ConnectAsync(alex);

        await socket.SendAsync(new { type = "join", groupId = strangers });
        var refusedReal = await socket.ReceiveAsync();

        await socket.SendAsync(new { type = "join", groupId = Guid.CreateVersion7() });
        var refusedFake = await socket.ReceiveAsync();

        // Identical answers, deliberately: any difference turns the socket into an oracle for
        // enumerating group ids.
        refusedReal.GetProperty("type").GetString().Should().Be("error");
        refusedFake.GetProperty("type").GetString().Should().Be("error");
        refusedFake.GetProperty("message").GetString()
            .Should().Be(refusedReal.GetProperty("message").GetString());

        chris.Username.Should().NotBeNullOrEmpty();
    }

    [Fact]
    public async Task A_position_reaches_a_convoy_peer_and_never_its_own_sender()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        await alexSocket.SendAsync(new
        {
            type = "location",
            lat = 51.05431,
            lon = 3.71742,
            headingDeg = 142.5,
            speedKmh = 48.3,
            ts = 1_754_923_456_789L,
        });

        var frame = await blakeSocket.ReceiveAsync();
        frame.GetProperty("type").GetString().Should().Be("positions");

        var peer = frame.GetProperty("peers")[0];
        peer.GetProperty("u").GetGuid().Should().Be(alex.UserId);
        peer.GetProperty("lat").GetDouble().Should().BeApproximately(51.05431, 0.00001);
        peer.GetProperty("ttl").GetInt32().Should().Be(20);

        // The sender must not see itself: the client sets its own marker locally and would draw a
        // duplicate — and, once voice exists, play its own audio back.
        await alexSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_position_carries_no_group_and_still_reaches_every_group()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var cass = await _factory.SignInAsync();

        var convoy = await ConvoyOf(alex, blake);
        var circle = await CircleOf(alex, cass);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        using var cassSocket = await ConnectAsync(cass);
        await JoinAsync(blakeSocket, convoy);
        await JoinAsync(cassSocket, circle);

        // Note alex joins nothing. A fix belongs to the rider, not to a group, so sending one does
        // not require having joined anything — which is the whole point of dropping groupId.
        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });

        (await blakeSocket.ReceiveAsync()).GetProperty("peers")[0]
            .GetProperty("u").GetGuid().Should().Be(alex.UserId);
        (await cassSocket.ReceiveAsync()).GetProperty("peers")[0]
            .GetProperty("u").GetGuid().Should().Be(alex.UserId);
    }

    [Fact]
    public async Task A_paused_circle_member_position_is_not_relayed()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var circle = await CircleOf(alex, blake);

        (await alex.PutAsJsonAsync($"/api/circles/{circle}/sharing", new { sharing = false }))
            .EnsureSuccessStatusCode();

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(blakeSocket, circle);

        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });

        // Pause is enforced server-side on the live path too, so a stale client build cannot keep
        // broadcasting after the rider believes they stopped.
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_destination_offer_and_vote_reach_the_convoy()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        await alexSocket.SendAsync(new
        {
            type = "spin_offer",
            groupId = convoy,
            candidates = new[]
            {
                new { lat = 51.0, lon = 3.7, name = "Option 1" },
                new { lat = 51.1, lon = 3.8, name = "Option 2" },
            },
        });

        var offer = await blakeSocket.ReceiveAsync();
        offer.GetProperty("type").GetString().Should().Be("spin_offer");
        offer.GetProperty("user").GetGuid().Should().Be(alex.UserId);
        offer.GetProperty("candidates").GetArrayLength().Should().Be(2);

        await blakeSocket.SendAsync(new { type = "spin_vote", groupId = convoy, index = 1 });

        var vote = await alexSocket.ReceiveAsync();
        vote.GetProperty("type").GetString().Should().Be("spin_vote");
        vote.GetProperty("user").GetGuid().Should().Be(blake.UserId);
        vote.GetProperty("index").GetInt32().Should().Be(1);
    }

    [Fact]
    public async Task One_invalid_candidate_voids_the_whole_offer()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        await alexSocket.SendAsync(new
        {
            type = "spin_offer",
            groupId = convoy,
            candidates = new[]
            {
                new { lat = 51.0, lon = 3.7 },
                new { lat = 999.0, lon = 3.8 },
            },
        });

        // Relaying the shorter list would leave riders voting on different sheets, and index 1
        // would then mean two different places on two phones.
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_vote_outside_the_sheet_is_dropped()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        await alexSocket.SendAsync(new { type = "spin_vote", groupId = convoy, index = 7 });

        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_circle_refuses_a_destination_offer()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var circle = await CircleOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, circle);
        await JoinAsync(blakeSocket, circle);

        await alexSocket.SendAsync(new
        {
            type = "spin_offer",
            groupId = circle,
            candidates = new[] { new { lat = 51.0, lon = 3.7 } },
        });

        // The highest-consequence rule in the convoy/circle merge, enforced on the wire and not
        // only in the domain: a circle must never gain convoy behaviour.
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_break_request_reaches_the_convoy_with_its_sender_and_position()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        // Any rider may ask, not only the host (owner decision, #632).
        await blakeSocket.SendAsync(new { type = "break_request", groupId = convoy, lat = 51.05, lon = 3.72 });

        var request = await alexSocket.ReceiveAsync();
        request.GetProperty("type").GetString().Should().Be("break_request");
        request.GetProperty("groupId").GetGuid().Should().Be(convoy);
        request.GetProperty("user").GetGuid().Should().Be(blake.UserId);
        request.GetProperty("lat").GetDouble().Should().Be(51.05);
        request.GetProperty("lon").GetDouble().Should().Be(3.72);

        // The sender already knows it asked.
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_break_request_without_a_valid_position_is_dropped()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        await blakeSocket.SendAsync(new { type = "break_request", groupId = convoy, lat = 91.0, lon = 3.72 });
        await blakeSocket.SendAsync(new { type = "break_request", groupId = convoy });

        await alexSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_circle_refuses_break_requests_and_regroup_pins()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var circle = await CircleOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, circle);
        await JoinAsync(blakeSocket, circle);

        // Alex owns the circle, so this is the kind gate refusing, not the host gate.
        await alexSocket.SendAsync(new { type = "break_request", groupId = circle, lat = 51.0, lon = 3.7 });
        await alexSocket.SendAsync(new { type = "regroup_pin", groupId = circle, lat = 51.0, lon = 3.7 });

        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_regroup_pin_from_the_host_reaches_the_convoy()
    {
        var host = await _factory.SignInAsync();
        var rider = await _factory.SignInAsync();
        var convoy = await ConvoyOf(host, rider);

        using var hostSocket = await ConnectAsync(host);
        using var riderSocket = await ConnectAsync(rider);
        await JoinAsync(hostSocket, convoy);
        await JoinAsync(riderSocket, convoy);

        await hostSocket.SendAsync(new
        {
            type = "regroup_pin", groupId = convoy, lat = 50.75, lon = 3.6, label = "  Shell Ronse  ",
        });

        var pin = await riderSocket.ReceiveAsync();
        pin.GetProperty("type").GetString().Should().Be("regroup_pin");
        pin.GetProperty("groupId").GetGuid().Should().Be(convoy);
        pin.GetProperty("user").GetGuid().Should().Be(host.UserId);
        pin.GetProperty("lat").GetDouble().Should().Be(50.75);
        pin.GetProperty("lon").GetDouble().Should().Be(3.6);
        pin.GetProperty("label").GetString().Should().Be("Shell Ronse");
        pin.GetProperty("clear").GetBoolean().Should().BeFalse();
    }

    [Fact]
    public async Task A_regroup_pin_from_a_member_who_is_not_the_host_is_refused()
    {
        var host = await _factory.SignInAsync();
        var rider = await _factory.SignInAsync();
        var convoy = await ConvoyOf(host, rider);

        using var hostSocket = await ConnectAsync(host);
        using var riderSocket = await ConnectAsync(rider);
        await JoinAsync(hostSocket, convoy);
        await JoinAsync(riderSocket, convoy);

        await riderSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, lat = 50.75, lon = 3.6 });
        await riderSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, clear = true });

        await hostSocket.ShouldStaySilent();

        // Refused, and not remembered either: a rider joining now is told nothing.
        using var late = await ConnectAsync(rider);
        await JoinAsync(late, convoy);
        await late.ShouldStaySilent();
    }

    [Fact]
    public async Task A_rider_rejoining_is_told_the_latest_pin_and_nothing_once_it_is_cleared()
    {
        var host = await _factory.SignInAsync();
        var rider = await _factory.SignInAsync();
        var convoy = await ConvoyOf(host, rider);

        using var hostSocket = await ConnectAsync(host);
        await JoinAsync(hostSocket, convoy);

        // Each pin is read off a live socket before the next step, so the server has handled it:
        // the host's frames and the rider's join arrive on different sockets, in no fixed order.
        using (var live = await ConnectAsync(rider))
        {
            await JoinAsync(live, convoy);
            await hostSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, lat = 50.75, lon = 3.6, label = "First" });
            await hostSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, lat = 50.8, lon = 3.65, label = "Second" });
            (await live.ReceiveAsync()).GetProperty("label").GetString().Should().Be("First");
            (await live.ReceiveAsync()).GetProperty("label").GetString().Should().Be("Second");
        }

        // A new pin replaces the old one: the rider back from a tunnel is told one place, the
        // newest, and not a history to pick from.
        using (var back = await ConnectAsync(rider))
        {
            await JoinAsync(back, convoy);
            var pin = await back.ReceiveAsync();
            pin.GetProperty("label").GetString().Should().Be("Second");
            pin.GetProperty("lat").GetDouble().Should().Be(50.8);
            await back.ShouldStaySilent();
        }

        using (var live = await ConnectAsync(rider))
        {
            await JoinAsync(live, convoy);
            (await live.ReceiveAsync()).GetProperty("label").GetString().Should().Be("Second");
            await hostSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, clear = true });
            (await live.ReceiveAsync()).GetProperty("clear").GetBoolean().Should().BeTrue();
        }

        using var again = await ConnectAsync(rider);
        await JoinAsync(again, convoy);
        await again.ShouldStaySilent();
    }

    [Fact]
    public async Task A_cleared_pin_reaches_the_convoy_as_a_clear_with_no_position()
    {
        var host = await _factory.SignInAsync();
        var rider = await _factory.SignInAsync();
        var convoy = await ConvoyOf(host, rider);

        using var hostSocket = await ConnectAsync(host);
        using var riderSocket = await ConnectAsync(rider);
        await JoinAsync(hostSocket, convoy);
        await JoinAsync(riderSocket, convoy);

        await hostSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, clear = true });

        var clear = await riderSocket.ReceiveAsync();
        clear.GetProperty("type").GetString().Should().Be("regroup_pin");
        clear.GetProperty("clear").GetBoolean().Should().BeTrue();
        clear.TryGetProperty("lat", out _).Should().BeFalse();
        clear.TryGetProperty("lon", out _).Should().BeFalse();
    }

    [Fact]
    public async Task The_pin_is_forgotten_when_the_convoy_ends()
    {
        var host = await _factory.SignInAsync();
        var rider = await _factory.SignInAsync();
        var convoy = await ConvoyOf(host, rider);

        using var hostSocket = await ConnectAsync(host);
        using var riderSocket = await ConnectAsync(rider);
        await JoinAsync(hostSocket, convoy);
        await JoinAsync(riderSocket, convoy);

        await hostSocket.SendAsync(new { type = "regroup_pin", groupId = convoy, lat = 50.75, lon = 3.6 });
        (await riderSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("regroup_pin");

        var relay = _factory.Services.GetRequiredService<LiveRelay>();
        relay.RegroupPinFor(convoy).Should().NotBeNull();

        (await rider.DeleteAsync($"/api/groups/{convoy}/membership")).EnsureSuccessStatusCode();
        relay.RegroupPinFor(convoy).Should().NotBeNull("the convoy still has its host");

        (await host.DeleteAsync($"/api/groups/{convoy}/membership")).EnsureSuccessStatusCode();
        relay.RegroupPinFor(convoy).Should().BeNull();
    }

    [Fact]
    public async Task Unknown_and_malformed_frames_are_ignored_without_breaking_the_connection()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        // The retired JSON voice chunk is just another unknown type now.
        await alexSocket.SendAsync(new { type = "ptt_audio", groupId = convoy, chunk = "AAAA" });
        await alexSocket.SendAsync(new { type = "not_a_real_frame" });
        await alexSocket.SendAsync("{ this is not json");

        await blakeSocket.ShouldStaySilent();

        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("positions");
    }

    [Fact]
    public async Task Voice_reaches_an_opted_in_convoy_peer_and_nobody_else()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var cass = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);
        var circle = await CircleOf(alex, cass);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        using var cassSocket = await ConnectAsync(cass);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(alexSocket, circle, voice: true);
        await JoinAsync(blakeSocket, convoy, voice: true);
        await JoinAsync(cassSocket, circle, voice: true);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        var start = await blakeSocket.ReceiveAsync();
        start.GetProperty("type").GetString().Should().Be("ptt_start");
        start.GetProperty("user").GetGuid().Should().Be(alex.UserId);
        start.GetProperty("groupId").GetGuid().Should().Be(convoy);

        var packets = PacketBlock([0xF8, 0x01, 0x02], [0xF8, 0xAA]);
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, packets));

        // Header rebuilt with the talker's id, packets byte for byte.
        var down = await blakeSocket.ReceiveBinaryAsync();
        down.Should().Equal([0x01, .. BigEndian(convoy), .. BigEndian(alex.UserId), .. packets]);

        await alexSocket.SendAsync(new { type = "ptt_end", groupId = convoy });
        var end = await blakeSocket.ReceiveAsync();
        end.GetProperty("type").GetString().Should().Be("ptt_end");
        end.GetProperty("user").GetGuid().Should().Be(alex.UserId);
        end.GetProperty("groupId").GetGuid().Should().Be(convoy);

        // A circle shares alex's position, never their voice; and the talker hears no echo.
        await cassSocket.ShouldStaySilent();
        await alexSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task Ptt_start_on_a_circle_relays_nothing_and_keeps_the_socket()
    {
        var alex = await _factory.SignInAsync();
        var cass = await _factory.SignInAsync();
        var circle = await CircleOf(alex, cass);

        using var alexSocket = await ConnectAsync(alex);
        using var cassSocket = await ConnectAsync(cass);
        await JoinAsync(alexSocket, circle, voice: true);
        await JoinAsync(cassSocket, circle, voice: true);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = circle });
        await alexSocket.SendBinaryAsync(VoiceUp(circle, PacketBlock([0xF8, 0x01])));

        await cassSocket.ShouldStaySilent();

        // Dropped, not refused: an `error` frame would make the client hang up.
        await alexSocket.ShouldStaySilent();
        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });
        (await cassSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("positions");
    }

    [Fact]
    public async Task A_member_who_did_not_opt_into_voice_neither_hears_nor_talks()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(blakeSocket, convoy);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock([0xF8, 0x01])));
        await alexSocket.SendAsync(new { type = "ptt_end", groupId = convoy });

        // The shipped iOS client throws on a binary frame; it must get none, nor the ptt_* frames.
        await blakeSocket.ShouldStaySilent();

        // And its talk button, which sends ptt_start with no audio, opens nothing.
        await blakeSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        await blakeSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock([0xF8, 0x01])));
        await alexSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_reconnect_mid_talk_ends_the_talk()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(blakeSocket, convoy, voice: true);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_start");

        using var fresh = await ConnectAsync(alex);

        var end = await blakeSocket.ReceiveAsync();
        end.GetProperty("type").GetString().Should().Be("ptt_end");
        end.GetProperty("user").GetGuid().Should().Be(alex.UserId);
    }

    [Fact]
    public async Task A_socket_closing_mid_talk_ends_the_talk()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(blakeSocket, convoy, voice: true);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_start");

        await alexSocket.CloseAsync();
        alexSocket.Dispose();

        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_end");
    }

    [Fact]
    public async Task Leaving_the_convoy_mid_talk_ends_the_talk()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var cass = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);
        var circle = await CircleOf(alex, cass);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        // Still joined to the circle, so the socket stays open and only the session ends.
        await JoinAsync(alexSocket, circle, voice: true);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(blakeSocket, convoy, voice: true);

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_start");

        (await alex.DeleteAsync($"/api/groups/{convoy}/membership")).EnsureSuccessStatusCode();

        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_end");

        await alexSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock([0xF8, 0x01])));
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task Malformed_or_unsessioned_voice_frames_reach_nobody_and_keep_the_socket()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy, voice: true);
        await JoinAsync(blakeSocket, convoy, voice: true);

        // No session yet.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock([0xF8, 0x01])));

        await alexSocket.SendAsync(new { type = "ptt_start", groupId = convoy });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("ptt_start");

        var good = PacketBlock([0xF8, 0x01]);
        // Wrong group.
        await alexSocket.SendBinaryAsync(VoiceUp(Guid.CreateVersion7(), good));
        // Wrong version.
        await alexSocket.SendBinaryAsync([0x02, .. BigEndian(convoy), .. good]);
        // Length says three bytes, two follow.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, [0x00, 0x03, 0xF8, 0x01]));
        // Trailing byte after the last packet.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, [.. good, 0x00]));
        // An empty packet.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, [0x00, 0x00]));
        // No packets at all.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, []));
        // Seven packets.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock([.. Enumerable.Repeat<byte[]>([0xF8], 7)])));
        // Over 4 KiB.
        await alexSocket.SendBinaryAsync(VoiceUp(convoy, PacketBlock(new byte[2100], new byte[2100])));

        await blakeSocket.ShouldStaySilent();

        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });
        (await blakeSocket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("positions");
    }

    [Fact]
    public void Voice_ids_are_big_endian_on_the_wire()
    {
        // The same vector is hard-coded in the shared RelayProtocolTest: Guid.ToByteArray() would
        // swap the first three groups and every client would disagree on every id.
        var groupId = Guid.Parse("00112233-4455-6677-8899-aabbccddeeff");
        var sender = Guid.Parse("ffeeddcc-bbaa-9988-7766-554433221100");
        var vector = Convert.FromHexString("00112233445566778899aabbccddeeff");
        byte[] packets = [0x00, 0x01, 0xF8];

        VoiceFrame.TryParse([0x01, .. vector, .. packets], out var parsed, out var block).Should().BeTrue();
        parsed.Should().Be(groupId);
        block.ToArray().Should().Equal(packets);

        var down = VoiceFrame.Relay(groupId, sender, packets);
        down.Should().Equal(
            [0x01, .. vector, .. Convert.FromHexString("ffeeddccbbaa99887766554433221100"), .. packets]);
    }

    [Fact]
    public async Task A_place_event_recorded_over_http_reaches_a_connected_circle_member()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var circle = await CircleOf(alex, blake);

        (await alex.PostAsJsonAsync($"/api/circles/{circle}/places",
                new { place = new { id = 42L, name = "Home", radiusMeters = 150.0, latitude = 51.0, longitude = 3.7 } }))
            .EnsureSuccessStatusCode();

        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(blakeSocket, circle);

        (await alex.PostAsJsonAsync($"/api/circles/{circle}/events",
                new { placeId = 42L, kind = "arrive", timestampMs = 1_754_923_456_789L }))
            .EnsureSuccessStatusCode();

        var frame = await blakeSocket.ReceiveAsync();
        frame.GetProperty("type").GetString().Should().Be("place_event");
        frame.GetProperty("user").GetGuid().Should().Be(alex.UserId);
        frame.GetProperty("placeId").GetInt64().Should().Be(42);
        frame.GetProperty("placeName").GetString().Should().Be("Home");
        // Lowercase wire vocabulary and the short `ts` key — the mobile client's
        // relay parser rejects the frame on either mismatch (issue #74).
        frame.GetProperty("kind").GetString().Should().Be("arrive");
        frame.GetProperty("ts").GetInt64().Should().Be(1_754_923_456_789L);
    }

    [Fact]
    public async Task Leaving_a_group_stops_its_traffic_immediately()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var blakeSocket = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(blakeSocket, convoy);

        (await blake.DeleteAsync($"/api/groups/{convoy}/membership"))
            .EnsureSuccessStatusCode();

        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });

        // Spec §11 wants this instant. Waiting for the periodic sweep would mean a rider who has
        // just walked out keeps watching the ride for another quarter minute.
        await blakeSocket.ShouldStaySilent();
    }

    [Fact]
    public async Task A_reconnect_replaces_the_previous_socket()
    {
        var alex = await _factory.SignInAsync();
        var blake = await _factory.SignInAsync();
        var convoy = await ConvoyOf(alex, blake);

        using var alexSocket = await ConnectAsync(alex);
        using var stale = await ConnectAsync(blake);
        await JoinAsync(alexSocket, convoy);
        await JoinAsync(stale, convoy);

        using var fresh = await ConnectAsync(blake);
        await JoinAsync(fresh, convoy);

        await alexSocket.SendAsync(new { type = "location", lat = 51.0, lon = 3.7, ts = 1L });

        // Only the newest socket is fed. A ghost that keeps receiving after a reconnect is both a
        // leak and a privacy problem — it outlives the rider's intent to be connected.
        (await fresh.ReceiveAsync()).GetProperty("type").GetString().Should().Be("positions");
        await stale.ShouldStaySilent();
    }

    private static Uri LiveUri() => new("http://localhost/api/live");

    private async Task<LiveSocket> ConnectAsync(SignedInClient rider)
    {
        var client = _factory.Server.CreateWebSocketClient();
        var token = rider.Client.DefaultRequestHeaders.Authorization!.Parameter;
        client.ConfigureRequest = request => request.Headers["Authorization"] = $"Bearer {token}";

        return new LiveSocket(await client.ConnectAsync(LiveUri(), CancellationToken.None));
    }

    private static async Task JoinAsync(LiveSocket socket, Guid groupId, bool voice = false)
    {
        if (voice)
            await socket.SendAsync(new { type = "join", groupId, voice = "opus1" });
        else
            await socket.SendAsync(new { type = "join", groupId });
        (await socket.ReceiveAsync()).GetProperty("type").GetString().Should().Be("joined");
    }

    /// <summary>
    /// RFC 4122 byte order, written out independently of the code under test: the hex digits of
    /// the canonical form, in order.
    /// </summary>
    private static byte[] BigEndian(Guid id) => Convert.FromHexString(id.ToString("N"));

    private static byte[] VoiceUp(Guid groupId, byte[] packets) => [0x01, .. BigEndian(groupId), .. packets];

    private static byte[] PacketBlock(params byte[][] packets) =>
        [.. packets.SelectMany(p => (byte[])[(byte)(p.Length >> 8), (byte)p.Length, .. p])];

    private Task<Guid> ConvoyOf(SignedInClient owner, SignedInClient guest, bool acceptInvite = true) =>
        GroupOf("convoys", owner, guest, acceptInvite);

    private Task<Guid> CircleOf(SignedInClient owner, SignedInClient guest) =>
        GroupOf("circles", owner, guest, acceptInvite: true);

    private async Task<Guid> GroupOf(
        string kind, SignedInClient owner, SignedInClient guest, bool acceptInvite)
    {
        (await owner.PostAsJsonAsync("/api/friends/requests", new { username = guest.Username }))
            .EnsureSuccessStatusCode();
        (await guest.PostAsJsonAsync($"/api/friends/requests/{owner.UserId}/respond", new { accept = true }))
            .EnsureSuccessStatusCode();

        var created = await (await owner.PostAsJsonAsync($"/api/{kind}", new { name = "ride" }))
            .Content.ReadFromJsonAsync<JsonElement>();
        var groupId = created.GetProperty("id").GetGuid();

        (await owner.PostAsJsonAsync($"/api/groups/{groupId}/invitations", new { username = guest.Username }))
            .EnsureSuccessStatusCode();

        if (acceptInvite)
            (await guest.PostAsJsonAsync($"/api/groups/{groupId}/invitations/respond", new { accept = true }))
                .EnsureSuccessStatusCode();

        return groupId;
    }

    /// <summary>A connected relay socket, with the send/receive shape these tests keep needing.</summary>
    private sealed class LiveSocket(WebSocket socket) : IDisposable
    {
        /// <summary>
        /// Long enough to be a real answer on a loaded CI box, short enough that a test asserting
        /// silence does not dominate the suite.
        /// </summary>
        private static readonly TimeSpan Quiet = TimeSpan.FromMilliseconds(750);

        private static readonly TimeSpan Patient = TimeSpan.FromSeconds(5);

        public Task SendAsync(object payload) => SendAsync(JsonSerializer.Serialize(payload));

        public async Task SendAsync(string raw) =>
            await socket.SendAsync(
                Encoding.UTF8.GetBytes(raw), WebSocketMessageType.Text, true, CancellationToken.None);

        public async Task SendBinaryAsync(byte[] bytes) =>
            await socket.SendAsync(bytes, WebSocketMessageType.Binary, true, CancellationToken.None);

        public Task CloseAsync() =>
            socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);

        public async Task<JsonElement> ReceiveAsync()
        {
            var frame = await TryReceiveAsync(Patient);
            frame.Should().NotBeNull("a frame was expected");
            frame!.Value.Type.Should().Be(WebSocketMessageType.Text);
            return JsonDocument.Parse(frame.Value.Bytes).RootElement.Clone();
        }

        public async Task<byte[]> ReceiveBinaryAsync()
        {
            var frame = await TryReceiveAsync(Patient);
            frame.Should().NotBeNull("a frame was expected");
            frame!.Value.Type.Should().Be(WebSocketMessageType.Binary);
            return frame.Value.Bytes;
        }

        /// <summary>
        /// Asserts nothing arrives, text or binary. Every use of this is a privacy claim — a frame
        /// that must not reach this rider — so it waits rather than polling once.
        /// </summary>
        public async Task ShouldStaySilent()
        {
            var frame = await TryReceiveAsync(Quiet);
            frame.Should().BeNull("no frame should have reached this rider");
        }

        private async Task<(WebSocketMessageType Type, byte[] Bytes)?> TryReceiveAsync(TimeSpan timeout)
        {
            var buffer = new byte[64 * 1024];
            using var cancellation = new CancellationTokenSource(timeout);

            try
            {
                var result = await socket.ReceiveAsync(buffer, cancellation.Token);
                return result.MessageType == WebSocketMessageType.Close
                    ? null
                    : (result.MessageType, buffer[..result.Count]);
            }
            catch (OperationCanceledException)
            {
                return null;
            }
            catch (WebSocketException)
            {
                return null;
            }
        }

        public void Dispose() => socket.Dispose();
    }
}

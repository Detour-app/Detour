# Circles and convoys: one mechanism, two policies

How the two group features work, as built. Code across the backend and both apps
cites this file **by section number** — `docs/CIRCLES_AND_CONVOYS.md section 6`
and so on — so sections are stable; add at the end rather than renumbering.

Companion documents: the service's own rules are in
[BACKEND_SPEC.md](BACKEND_SPEC.md) (`spec §11` in backend comments is its live
relay section, not §11 here), and the wire vocabulary is mirrored in
`backend/Detour/Detour.Api/Live/LiveFrames.cs`. Where this file and that file
disagree, the code wins and this file is the bug.

---

## 1. The idea

A convoy and a circle are the same thing wearing different policy.

Both are a named group with a membership table, gated on friendship, with a live
position feed. What separates them is not structure but policy: how long the
group lives, whether anything is written down, how often a phone speaks, and
whether voice is allowed at all.

Building them as one entity was a decision, not an accident, and it comes with a
rule that keeps it honest: **if shared code has to ask "is this a convoy?" in
more than about three places, the merge has gone one layer too deep.** Today the
count is two, both in the relay — the voice gate and the destination-vote gate —
with every other difference expressed as data.

## 2. The two, side by side

|  | Convoy | Circle |
|---|---|---|
| For | A ride together | Family, housemates — who is where |
| Lifetime | Dies when the last member leaves | Persists, including while you are alone in it |
| Cadence | Seconds | Minutes |
| Position history | Nothing stored, ever | Latest fix per member, overwritten in place |
| Voice | Opus over binary frames, to opted-in members (§6.4) | **Never** |
| Shared destination vote | Yes | **No** |
| Sharing switch | Connected means sharing | Opt-in per member, pausable |
| Shared places, arrivals | — | Yes |

**Both are invite-only, and an invite requires an accepted friendship.** That is
what makes membership mean "granted access" rather than "found the room". It is
also why the friends screen and the circles screen are two views of one
relationship: you cannot be in a group with someone you are not friends with, so
un-friending someone is not a partial withdrawal.

**One exception: a convoy's invite link** (§4.1). The host of a convoy can hand
out a link that lets a rider who is not their friend join *that convoy* as a
guest. It never applies to a circle, never creates a friendship, and ends with
the convoy.

Neither ever exposes a member's trips, traces or map. A group shares live
position, and for circles a last-known position and arrival events. That is all.

## 3. The data model

One entity, discriminated by kind, with policy carried as columns rather than as
`if kind ==` branches in the handlers:

| Table | Holds |
|---|---|
| `groups` | id, kind (`convoy` / `circle`), name, owner, created |
| `group_members` | group, member, status (`invited` / `accepted`), joined, `is_sharing` |
| `member_fixes` | one row per (group, member): lat, lon, accuracy, instant. Circles only. |
| `circle_places` | a place shared into a circle by one member: identifier, name, radius |
| `place_events` | arrival/departure records, newest-N per circle |
| `convoy_invites` | a convoy's invite link: SHA-256 of the token (never the token), host, created, expires, revoked |
| `convoy_guests` | a rider who joined through a link: link, rider, joined, removed |

Two things carry the whole product distinction, and neither is an `if` in a
handler:

- **`GroupKind.DropWhenEmpty`** — the kind is a `SmartEnum` stored by name, and
  it *answers* whether an empty group should go, rather than the leave path
  asking what kind it holds. Empty-group deletion is the single most likely place
  for a shared handler to silently break circles: someone leaves your family
  circle, you are alone in it, and it evaporates. Asking the kind means the leave
  path has one behaviour and cannot forget a case.
- **`is_sharing` on the membership, not on the group.** Pausing is per person per
  circle. On the group it would make one member's pause everybody's.

`member_fixes` is one row per member, overwritten in place. No history table, no
trail — see §8.

Because kinds are stored by name, **reordering the enum members must never
silently remap existing rows** — the same rule as every other `SmartEnum` in the
backend.

## 4. The API surface

Two endpoint namespaces over one implementation, so the API reads by intent and
per-kind rules have an obvious home.

| Path | Notes |
|---|---|
| `POST`/`GET` `/api/convoys` · `/api/circles` | Create, list. Kind comes from the path. Each group carries `ownerId` — for a convoy, the host — so a client can hide host-only actions from everyone else (#676). When the owner leaves, ownership passes to the longest-standing accepted member; if only pending invitees remain, to the first of them to accept (#698). Deleting the account is the same departure, except that with no accepted member left the group is deleted with it (#964) |
| `POST /api/groups/{id}/invitations` | Membership *and* friendship required |
| `POST /api/groups/{id}/invitations/respond` | Accept or decline |
| `DELETE /api/groups/{id}/membership` | Leave; drops live sockets and the leaver's places and last fix |
| `PUT /api/circles/{id}/sharing` | Circles only — a convoy id answers 404, not "not applicable" |
| `POST`/`GET` `/api/circles/{id}/positions` | The low-cadence path (§10) |
| `POST`/`GET` `/api/circles/{id}/places` · `DELETE /api/circle-places/{id}` | Owner-only delete |
| `POST`/`GET` `/api/circles/{id}/events` | Arrivals and departures |
| `POST /api/me/fix` | One fix, fanned out to every group the caller shares with |
| `GET /api/live` | The WebSocket upgrade (§6) |

A group id that does not exist and a group you are not in produce the **same**
answer, so ids cannot be enumerated.

### 4.1 Convoy invite links

The server half of joining a convoy without being friends (#641, part of #634).
The Android app joins by pasted link (#763) or by tapping one (#764, below).

| Path | Who | Answer |
|---|---|---|
| `POST /api/convoys/{id}/invite-link` | Host | `201 { token, expiresAtMs }`. Revokes any link still usable, so a convoy has at most one |
| `DELETE /api/convoys/{id}/invite-link` | Host | `204`. Stops new joins; guests already in stay |
| `GET /api/convoys/{id}/guests` | Host | `{ inviteExpiresAtMs, guests: [{ id, username, joinedAtMs }] }` — guests still in the convoy; `inviteExpiresAtMs` is null when no link is usable |
| `DELETE /api/convoys/{id}/guests/{riderId}` | Host | `204`, and the rider's live sockets for the convoy drop at once. `404` for anyone who did not join by link, including the host |
| `POST /api/convoys/join` `{ token }` | Any signed-in rider | `200` with the convoy, the caller an accepted member. `404` unknown token, `410` revoked or expired, `403` removed by the host, `400` the convoy already has 8 link guests, `429` too many attempts |
| `POST /api/convoys/join/preview` `{ token }` | Any signed-in rider | `200 { convoyName, hostUsername, riderCount, expiresAtMs, alreadyMember }` without joining, for the join confirm screen (#775). `riderCount` counts accepted members, host included. Refuses exactly as join would, with the same codes, and counts against the same caps |

The rules, and why each one is there:

- **Host means the convoy's owner.** Any other member gets `403`; a non-member
  gets the same `404` as for a convoy that does not exist (§9.4). A circle id
  answers `404`: circles keep the friends-only rule.
- **The token is 256 bits from `RandomNumberGenerator`**, base64url, returned
  once. Only its SHA-256 is stored, as for API keys, so the table hands nothing
  usable to whoever reads it. It travels in the request body rather than the
  path, which keeps it out of access logs.
- **Expiry is whichever comes first:** the convoy ending (the rows cascade with
  the group — a convoy ends when its last member leaves) or 12 hours after
  minting (`DetourLimits.ConvoyInviteLifetime`).
- **A guest is an ordinary accepted `group_members` row**, so the relay, voice
  and votes need no second path. The `convoy_guests` row is what lets the host
  list who came in by link and what keeps a removed guest out: removal sets
  `removed_at`, and every link the convoy has, including one minted later,
  refuses that rider from then on (#698): a removal is from the convoy, and a
  host re-sharing a link for latecomers is not inviting back whoever they
  removed. A guest who left on their own may rejoin with the same link.
- **No friendship is created**, and the guest loses access when the convoy ends
  because their membership goes with it.
- **At most 8 link guests per convoy** (`DetourLimits.MaxConvoyGuests`, owner
  decision on #641; the host cannot raise it). The count is over every link the
  convoy has had, so minting a new link does not reset it, and only guests still
  in the convoy count: one the host removed or who left frees the seat, and so
  does a guest who became host when the previous one left. Friends
  invited the ordinary way are not guests and do not count. The 9th join answers
  `400` with `ConvoyInvite.ConvoyFull`.
- **Join attempts are capped per token and per address**
  (`DetourLimits.ConvoyJoinsPerToken` / `ConvoyJoinsPerIp` per
  `ConvoyJoinWindow`), on top of the global limiter, and refused attempts count.
  A preview spends from the same buckets, so previewing is no faster a way to
  probe tokens than joining.
  The address is the connection address after the forwarded-headers rewrite,
  the same rule the global limiter follows. The counters are in process memory:
  a restart resets them, and a multi-instance deployment would count per
  instance.

#### Opening a link in the app (#764)

The link is `<API base>/convoy-invite#<token>` (shared `convoyInviteLink`). The
token rides in the fragment, which a browser never sends, so neither page below
ever sees it.

| Path | Answer |
|---|---|
| `GET /.well-known/assetlinks.json` | The Digital Asset Links file for this host: one `android_app` statement per configured applicationId, `[]` when none is configured |
| `GET /convoy-invite` | A short page (EN + NL) saying to open the link on a phone with Detour, with a button to `AppLinks:InstallUrl` |

Both are public, outside `/api`, and left out of the OpenAPI document. The
Android manifest claims `https://<api.url host><api.url path>/convoy-invite`
with `autoVerify`, from the `api.url` the APK was built with. Android fetches
the asset file from that host once per install or update, and on a match a
tapped link opens the app straight on Friends, where the join confirm screen
takes it (signed out: sign in first, then the screen opens). No match, and the
link opens the page in the browser. The rider can still paste the link in the
app, which is also the only way for a server typed in Settings rather than
baked in: a manifest can't follow a runtime setting. Tapping a link is behind
the same `convoy-join-link` flag as pasting one.

**Setting the fingerprints (self-hosters).** They are the SHA-256 of the
certificate *your* APKs are signed with, so each deployment sets its own, in
`docker/prod/.env`:

```sh
# release build
keytool -list -v -keystore release.jks -alias <alias> | grep SHA256
# debug build (applicationId suffix .debug)
keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android | grep SHA256
```

```dotenv
APP_LINKS_SHA256=14:6D:E9:...:44:E5
APP_LINKS_DEBUG_SHA256=
APP_LINKS_INSTALL_URL=https://example.org/how-to-install
```

The compose file maps these to `AppLinks:Android:0` (`io.github.maxke24.detour`)
and `:1` (`.debug`); an entry without a fingerprint is left out. A Play-signed
build is signed with Play's app-signing key, not the upload key: take that
fingerprint from the Play Console. Then check what Android sees:

```sh
curl -s https://api.example.com/.well-known/assetlinks.json
adb shell pm verify-app-links --re-verify io.github.maxke24.detour
adb shell pm get-app-links io.github.maxke24.detour   # api.example.com: verified
```

The file must answer `200` with JSON over HTTPS, without a redirect. The
one-hostname nginx proxy (`docker/prod/nginx`) routes both paths to the API; a
tunnel or proxy of your own needs the same two exact paths. iOS Universal Links
are not built.

> **Path naming, learned the hard way.** Do not name anything under `/route…`.
> A public hostname sharing a tunnel with GraphHopper matches `/route` as a
> *prefix*, so `/routes/*` never reaches this service — it answers 404 from
> GraphHopper while the identical path returns 401 correctly on localhost. That
> is why route sharing lives at `/shared-routes/*`. Verify every new endpoint
> through the public hostname, not just the box.

## 5. The clients

| File | Role |
|---|---|
| `shared/…/data/Groups.kt` | Membership calls for both kinds, taking the kind as a parameter |
| `shared/…/data/CircleFixes.kt` | The low-cadence position path |
| `shared/…/data/CircleEvents.kt` | Arrival/departure feed and the on-device geofence evaluator |
| `shared/…/data/CirclePresence.kt` | The presence tick both platforms run: the guards, the sharing filter, the evaluator lifecycle, the trust check and the cadence. Takes its three clocks as parameters — the file's own KDoc, "The three clocks", says why they must never collapse into fewer. |
| `shared/…/data/CircleNotifyPolicy.kt` | Which circles want delivery, and which caught-up arrivals are worth raising (the cap, the stale window, and newest-first *selection*, which both platforms then deliver in reverse — see its KDoc). Decisions only; the wording and the delivery are elsewhere. |
| `shared/…/drive/RelayProtocol.kt` | The wire codec — decodes the nine inbound frame types, builds the seven outbound ones. Pure, no socket, no state. |
| `shared/…/drive/ConvoyRelay.kt` | The relay's state machine — peers, push-to-talk membership, the spin vote, connect/backoff/reconnect — behind a `RelaySocket` seam. One implementation both platforms run, not two hand-rolled copies. |
| `shared/…/drive/RelaySocket.kt` | The seam: open/receive/send/close, with URL and bearer resolution left to whoever implements it |
| `app/…/net/OkHttpRelaySocket.kt` | Android's `RelaySocket`, over OkHttp's `WebSocket` |
| `app/…/net/ConvoyLiveClient.kt` | Android glue around `ConvoyRelay`: the `Features.liveRelay`/no-server guards, run-loop wiring, location forwarding |
| `app/…/convoy/ConvoyLiveService.kt` | Foreground service holding the socket while the screen is off |
| `app/…/tracking/TripTrackingService.kt` | Drives the circle tick — one collector, two sinks (§10). Owns the loop and the monotonic fix age; the decisions are `CirclePresence`'s. |
| `iosApp/Detour/UrlSessionRelaySocket.swift` | iOS's `RelaySocket`, over `URLSessionWebSocketTask` |
| `iosApp/Detour/ConvoyLiveClient.swift` | iOS glue around `ConvoyRelay`, the same shape as the Android object above, `ObservableObject`-published for SwiftUI |
| `iosApp/Detour/CircleSync.swift` | The same, on iOS. Its fix age is monotonic: `CLLocation` carries no uptime-stamped time, so `LocationBroadcast` stamps each fix against `ProcessInfo.systemUptime` on receipt, back-dated by the delivery lag. One residual gap versus Android — `systemUptime` does not advance across device sleep, so a fix held over a suspend reads younger than it is. |
| `app/…/notif/CircleNotifyService.kt`, `PlaceNotifications.kt` | Android's notification delivery: the foreground service, the channel, the `PendingIntent`. Policy comes from `CircleNotifyPolicy`. |
| `iosApp/Detour/CircleNotifications.swift` | iOS's delivery: `UNUserNotificationCenter`, authorization, the foreground catch-up sweep. Same policy source. |

The two UIs stay entirely separate. A circle screen and a convoy screen have
almost nothing visually in common, and merging them would be the one merge with
no payoff.

## 6. The live relay, on the wire

One WebSocket at `/api/live`, authenticated by the same rider token as every
REST call — an ordinary endpoint on the ordinary port, not a second listener.

### 6.1 One socket, many groups

A rider in a circle all day who also starts a convoy for a ride needs both at
once, so **joining adds a membership rather than replacing it**:

```
socket ──joined = {circle 2, convoy 7}──┬──► convoy 7    seconds
rider 3                                 │
                                        └──► circle 2    minutes
```

Consequences worth knowing before touching it:

- Each (group, member) pairing is validated independently. A connection can go
  stale in one group and stay valid in another, and is closed only when it holds
  no valid membership anywhere.
- A second connection for the same rider in the same group closes the first,
  rather than leaving a ghost that keeps receiving forever.
- Leaving a group drops that membership instantly; a periodic sweep re-validates
  every open connection, so a revocation from elsewhere lands within seconds.

### 6.2 Frames, client to server

Every frame is one JSON object with a `type`. A malformed frame is dropped
rather than closing an otherwise fine connection, and a client that floods has
frames dropped silently — telling it which ones it lost would be a second
channel to flood.

| `type` | Keys | Rules |
|---|---|---|
| `join` | `groupId`, optional `voice: "opus1"` | Must be an accepted membership. `voice` opts the socket into voice traffic (§6.4). Refusal comes back as `error`, worded the same whether the group is missing or you are not in it. |
| `location` | `lat`, `lon`, optional `accuracyM`, `headingDeg`, `speedKmh`, `ts` | **No `groupId`.** One fix is one fix; fanning it out to every group the sender shares with is the relay's job, not the phone's. Dropped entirely if the sender has paused sharing. In a circle it also overwrites the sender's stored last fix. |
| `spin_offer` | `groupId`, `candidates[]` of `{lat, lon, distanceM?, durationS?, name?}` | **Convoy only.** 1–3 candidates. One invalid candidate voids the whole frame — a rider must never vote on a sheet missing an option their peers can see. |
| `spin_vote` | `groupId`, `index` | **Convoy only.** Index 0–2; anything else is dropped rather than relayed as a vote for a candidate nobody offered. |
| `break_request` | `groupId`, `lat`, `lon` | **Convoy only.** Any rider may ask for a break (owner decision, #632). Dropped without a valid position. The relay keeps none: how long one stays on screen is the clients' call. |
| `regroup_pin` | `groupId`, then either `lat`, `lon`, optional `label` (≤ 80 chars) to set, or `clear: true` | **Convoy only, host only** — the convoy's owner (owner decision, #632). Anyone else's is dropped, not answered with `error`, because `error` is what a client closes its socket on. A set without a valid position, or with a longer label, is dropped rather than read as a clear. |

Voice (`ptt_start`, `ptt_end`, and binary frames) is in §6.4. The old JSON
`ptt_audio` is dropped like any unknown type.

None of these frames name the sender at all — the socket is already
authenticated to one rider, so there is nothing to carry. The account id only
shows up going the other way, in §6.3.

### 6.3 Frames, server to client

| `type` | Keys |
|---|---|
| `joined` | `groupId` |
| `error` | `message` — the client closes on this rather than sitting connected but never joined |
| `positions` | `peers[]` of `{u, lat, lon, h?, s?, ts, ttl}` |
| `left` | `user` |
| `spin_offer` / `spin_vote` | the client's frame plus `groupId` and `user` |
| `place_event` | `groupId`, `user`, `placeId`, `placeName`, `kind`, `ts` |
| `break_request` | `groupId`, `user`, `lat`, `lon` |
| `regroup_pin` | `groupId`, `user` (the host), `clear`; when `clear` is false also `lat`, `lon` and `label` if one was given |

Position keys are abbreviated and nothing else is: a position goes out several
times a minute per peer, multiplied by peers × riders, while every other frame
is rare enough that clarity is free.

**`u` on a peer inside `positions`, and `user` on `left`, `spin_offer`,
`spin_vote`, `break_request`, `regroup_pin` and `place_event`, all carry an
account id — not a handle.** The
keys did not change when this landed; only the type behind them did (`u` was a
username string, and is now a `Guid`). `positions` in particular carries no
handle anywhere in the frame: a peer's display label comes from the group's
membership, which the client already holds from having joined it, so it is not
worth repeating on the one frame that goes out several times a minute per
peer.

**`ttl` is per peer, not a client-side constant.** A convoy rider and a circle
member arrive on the same stream at wildly different cadences — 20 seconds for a
fix that came over a socket, 300 for one posted over HTTP — and a single
hardcoded staleness window either flickers circle members off the map between
updates or leaves a dropped convoy rider frozen on it.

**The relay remembers a convoy's latest `regroup_pin`, and nothing else.** A
pin is a standing instruction, not an event, so a rider who joins or rejoins —
back from a tunnel, or a fresh app start — is sent the current pin right after
`joined`. A new pin replaces it, a clear drops it, and it is forgotten when the
convoy ends (its last member leaves). It lives in memory only: a server restart
loses it, and the host drops it again. A client drops its own copy on every
reconnect and waits for the replay, so a pin moved or cleared while it was away
can't survive the gap.

**`place_event` is server-originated only.** A client cannot cause one by
sending it, which is why there is no inbound counterpart. It is also why there is
no push for arrivals: they reach an open app through this frame and a closed one
by polling the feed. Push exists only as a wake-up ping for circles and planned
rides; see `docs/PUSH.md`.

**Break requests and regroup pins become local notifications on a backgrounded
phone** (#906). `ConvoyLiveService` keeps the socket open while a convoy is
joined, so the frames arrive anyway and the service posts them on its own
`convoy_alerts` channel. No push is involved. They are not posted while the
app is on screen, where the pills already show them, and leaving the convoy
takes them down. Posting is behind the `convoy-alerts` flag (default off) until
it has been ridden with two riders.

### 6.4 Voice

Push-to-talk is convoy only, Opus packets in binary frames, relayed to the
convoy's other connected members that opted in with `join`'s
`"voice":"opus1"`, and never stored or logged. A socket that did not opt in
gets no voice traffic at all and cannot start a talk.

- `ptt_start` / `ptt_end` `{groupId}` open and close a talk session; the relay
  forwards them as `{type, user, groupId}`. A session also ends when the socket
  closes, is replaced by a reconnect, or loses the membership. A circle's
  `ptt_start` is dropped, not answered with `error`.
- Up: `0x01` · 16-byte groupId · 1–6 × (`u16` BE length · Opus packet).
  Down: `0x01` · 16-byte groupId · 16-byte sender id · the same packets.
  Ids are RFC 4122 byte order. At most 4 KiB; anything malformed, or for a
  convoy the socket is not talking in, is dropped silently.

Full rules are in [BACKEND_SPEC §11.3](BACKEND_SPEC.md#113-voice). Raw 16 kHz
PCM base64'd into JSON, the old format, cost roughly 40 KB/s per talker per
listener.

Android offers it behind the shared `Features.pushToTalk` kill switch (on) and
the remote flag `convoy-ptt` (`Flag.CONVOY_PTT`, off by default, switched on
per account from the backend). Only the talk button and the microphone prompt
are flagged: every Android rider in a convoy hears voice. The talk
button, and the microphone prompt, also need a device that can encode Opus
(API 29+); a rider on API 26–28 still opts in and hears everyone else. iOS has
no voice path yet: it never opts in, so the relay sends it no voice traffic.
On Android, audio focus (`GAIN_TRANSIENT_MAY_DUCK`), `MODE_IN_COMMUNICATION`
and the speaker route are taken only while someone is talking or a burst is
playing out, and handed back 1.5 s after the last one, so the rider's music
ducks under a voice rather than pausing for the whole convoy.

### 6.5 The gate that matters most

**Voice and destination votes are gated on kind, server-side, per frame.**
Hiding a button in the UI is not the fix: if `ptt_*` or `spin_*` were relayed for
any group a socket has joined, every circle would silently gain always-on voice
between people who signed up for a dot on a map. The check is re-run per frame
rather than cached from join time — stricter, and it costs nothing.

## 7. Policy split, line by line

| Dimension | Convoy | Circle | Expressed as |
|---|---|---|---|
| Lifetime | Dies when empty | Survives | `GroupKind.DropWhenEmpty` |
| Position retention | Nothing written | Latest fix only | `member_fixes`, written for circles only |
| Cadence | ~2 s | ~2 min | Client policy, no server code |
| Voice | Convoy-only rule | Never | Server-side kind check in the relay |
| Destination vote | Yes | Never | Server-side kind check in the relay |
| Sharing default | Connected = sharing | Opt-in, pausable | `group_members.is_sharing` |
| Size cap | None | 15 | Enforced on invite |
| Place events | — | Arrival / departure | Separate tables, circle-only |

Two of those rows are code that asks about kind — both in the relay, both the
gate in §6.5. Everything else is data.

## 8. What is persisted, and what is not

A circle whose positions live only in open sockets shows you nothing until the
other person opens the app — which is not the product. So a circle stores one row
per member: the latest fix, overwritten in place. No history, no trail. It exists
only for circles you joined, only while that circle's sharing switch is on, and
leaving deletes it.

That is a real change in what this service *is*: **for circles, it stops being
purely a relay and becomes an observer.** Defensible — opt-in, pausable,
latest-fix-only, deleted on leave — but it is the one place the server keeps
somebody's position, and it should stay the only one.

**Geofences are decided on the device — and, on Android, backed by the OS as
well (issue #91).** A circle place has a radius; whether you crossed it is
`GeofenceEvaluator`'s dwell/hysteresis arithmetic either way. The fix stream
itself still never leaves the device, and only the resulting arrival or
departure is posted — that part is unchanged. What changed: Android also
registers an OS geofence (two, actually — one per guard) for any place the
rider is presently within a few km of (`CirclePresence.PROXIMITY_GATE_RADIUS_M`),
so the transition fires the moment it happens instead of waiting for the next
poll tick. Only places currently nearby are ever handed to Play services, not
the rider's complete set — the poll tick stays as the correction path for
whatever the OS geofence misses (a dropped fence, a place added while
offline, a rider already inside the gate radius at cold start). This is a
deliberate, reasoned reversal of the original on-device-only design.

**Two detectors, one announcement (issue #273).** Both paths post through
`CircleEvents.record`, and it — not either caller — decides whether a
transition is the *first* announcement of a real change. Arrive and depart
alternate per place against a durable confirmed-inside set, so a fence and a
tick detecting the same crossing produce one event rather than two, and a cold
start whose in-memory dwell state is gone no longer re-announces an arrival
that is hours old. The two paths used to hold disjoint state and neither could
see what the other had posted; both halves of the rule now live in one place.

Because that memory is durable it outlives the process, so it can also drift:
force-stopped for hours, a rider can leave a place with no departure ever
announced. Every tick therefore reconciles the memory against the rider's
actual position before detecting anything new, announces any departure that was
missed while nothing was watching, and drops claims for places that no longer
exist. Without that pass a stale claim would swallow the rider's next real
arrival and the circle would show them parked somewhere permanently — a worse
failure than the duplicate the gate removes. Suppressed announcements are kept,
bounded, in Settings → Diagnostics, because a gate that drops events silently
would make a genuinely missed transition invisible.

Pausing is enforced **server-side as well as on the device**. Trusting the client
would mean a stale build keeps broadcasting after the user believes they stopped.

## 9. Security properties to preserve

1. **Membership is the only gate.** One function stands between an authenticated
   stranger and your live position, and it now protects two features — good for
   auditability, unforgiving of a mistake.
2. **Join re-checks, every time.** A circle connection can be open for days;
   being removed has to take effect without waiting for a reconnect.
3. **Eviction paths multiply.** Leaving, being removed, a session ending, and an
   out-of-band revocation all have to drop the right *memberships* without
   killing a connection still valid elsewhere.
4. **Existence and permission answer alike**, so ids cannot be enumerated.
5. **Pause is server-enforced** (§8).
6. **Voice and votes are gated on kind, server-side** (§6.5).
7. **The invite link is the only door that skips friendship** (§4.1): convoy
   only, host only, hashed, capped at 12 hours, revocable, rate-limited, and a
   removed guest stays out.

## 10. Battery and network

**One collector, two sinks.** The failure mode to design against is two
independent location subscriptions — the convoy's and the circle's — running
together during a ride and doubling the cost of the app's most expensive feature.
There is one location stream; convoys and circles are both sinks on it, and the
highest active cadence wins. Neither platform opens a second subscription.
Circle arrive/depart is decided on-device by `GeofenceEvaluator` arithmetic
either way; on Android it's *also* backed by an OS geofence for whichever
places the rider is presently near (issue #91) — no longer purely off the OS's
per-app region-monitoring budget, though the proximity gate keeps the
registered set to a handful of nearby places rather than the rider's full
set. (Android separately registers one further, unrelated geofence for
parked-state service dormancy, issue #90; it plays no part in circle
presence.)

Cadences, and why:

| Tick | Interval | Why |
|---|---|---|
| Convoy position | ~2 s | It is a live ride feed; anything slower reads as a frozen map |
| Circle position + geofence check, tracker up | 2 min | Presence, not a trail. "Last seen" stays current without a cost anyone notices, and the tick is a second sink on a location stream a trip, a joined convoy or a foregrounded map already pays for |
| Circle position + geofence check, parked | 15 min | Not a battery choice — WorkManager's minimum period. Since #90 `TripTrackingService` stops while parked, so `CircleSyncWorker` carries the tick, and 15 min is the shortest period the platform allows for periodic work |
| Circle tick with no circle to share with | 30 min, tracker up | What a rider who never touches the feature pays, and the delay before their first circle starts working. Parked, they get the 15-minute floor instead: `tick()` returns this longer interval but `CircleSyncWorker`'s period is fixed, so the backoff has nothing to act on |

Transport follows from that: a circle at minute cadence does not justify holding
a socket open all day, so the low-cadence path is a plain `POST` of the latest
fix (§4), and the socket is for when a screen is actually watching. It also
degrades gracefully when the phone has no connectivity.

## 11. What is not built

- **Push notifications.** No device tokens, no vendor push service (§6.3).
- **Voice on the clients.** The relay carries it (§6.4); the apps do not yet.
- **Convoy or circle history.** Nothing is written down for a convoy at all, and
  a circle keeps one row per member with no trail behind it. That is a decision,
  not a gap to fill.

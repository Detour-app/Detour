# Detour backend — behavioural specification

What the sync and social service does, described as **behaviour and rules**
rather than code. This is the document to read before changing the backend, and
the one to check a change against afterwards; backend comments cite its sections
by number (`spec §11`), so **section numbers are stable** — add at the end,
don't renumber.

Scope: the single service the Detour app authenticates against. Identity lives
in Keycloak and is described here only where the service depends on it. Routing
and geocoding are separate off-the-shelf products the app calls directly — see
[§14](#14-out-of-scope).

> This file replaced a pre-rewrite specification of the Python sync server it
> grew out of. Where the two differ, the differences are collected in
> [§17](#17-what-changed-when-identity-moved-to-keycloak).

---

## 1. Actors and credential types

Three credential paths. They never substitute for one another.

| Actor | Credential | Can do | Cannot do |
|---|---|---|---|
| **Rider** | Access token minted by the realm, bearer on every request | Everything under their own account, plus friend and group interactions | Read another rider's trips, ever |
| **Dashboard reader** | Read-only API key, as a header or a query parameter | Read *only its own owner's* rides, traces, stats, badges | Write anything; read anyone else's data |
| **Administrator** | A realm token carrying the `detour-admin` realm role: an ordinary rider's, or a service account's (the loop host's, §13) | Account metadata, row counts, deleting an account, revoking its dashboard keys, reading and marking problem reports (§15.11) | Read anyone's trips, traces, places or routes |

The live relay is not a fourth credential: it authenticates with the same rider
token over a WebSocket upgrade.

An account may hold several at once — a phone session, two dashboard keys.
Revoking one class does not disturb the others. Sessions and passwords belong to
the realm; dashboard keys belong to this service.

## 2. Privacy invariants

These are the product's promises. Each is enforced in exactly one place, and a
change must keep that property.

1. **Trip records are never returned to anyone but their owner.** No capability
   in the system reads another rider's trips.
2. **Traces (the fog-of-war lines) leave their owner through exactly one
   capability**, and only when *both* parties have opted into fog sharing.
   Sharing is off by default, reciprocal, and revocable — clearing it stops
   traces being served from the next request onwards.
3. **Friends otherwise see only aggregate numbers** the owner's own app computed
   (total distance, top speed, badges, …).
4. **Live position and voice are relayed only to a group's accepted members**,
   and only while a connection is actively joined to that group.
5. **Voice broadcast is rejected for any group that is not a convoy**, server
   side, regardless of what a client asks for.
6. **A member who pauses sharing has their live position dropped at the relay**,
   not merely suppressed on their own device, so an outdated client build cannot
   keep broadcasting after the user believes they stopped.
7. **A route can only be shared with an accepted friend**, and ending a
   friendship deletes every route shared between those two people in either
   direction. The same goes for invitations to each other's planned rides.
8. **A place shared into a circle is revoked when its owner leaves that circle.**
9. **Administrators see account metadata, row counts and problem reports
   only.** A problem report is the one thing a rider wrote that an administrator
   reads: its note and its event log, which never holds coordinates but does hold
   trip begin/end times and speeds — trip metadata an administrator can now read
   (owner decision, #811). It never names the account. Trips, traces, places and
   routes stay unreadable: the rules are not relaxed for administrators, and the
   guarantee is that no such capability exists — not that a permission
   withholds it.
10. **Credentials are never logged.** Anything resembling a key or a token is
    redacted on its way to a log, on both the access and the error path.

## 3. Domain concepts

| Concept | Meaning |
|---|---|
| **User** | A local account keyed on the realm's subject identifier: handle, optional address, a fog-sharing preference, plus the latest aggregate stats and badge map their app uploaded. Created the first time a token for an unseen subject arrives. |
| **Trip** | One recorded journey, identified by its start instant. Stored opaquely — the service does not interpret its contents beyond the start instant and, for dashboards, a handful of well-known fields (end instant, mode, distance, top speed, peak g-force). |
| **Trace** | One fog-of-war line: an ordered list of recorded points. Deduplicated by content, so re-uploading the same line is a no-op. |
| **Track point** | A single recorded position with an instant and, optionally, speed and lean angle. Unpacked from trace lines that carry timestamps; the unit dashboards read. Associated with a trip *by instant*, not by an identifier. |
| **Saved place** | A rider's own shortcut (home, work, a favourite viewpoint). Opaque, keyed by a client-assigned identifier. |
| **Badge** | An achievement identifier plus the instant it was first earned. |
| **Friendship** | A symmetric relationship between two riders, either pending (one side must accept) or accepted. |
| **Shared route** | A planned route one rider sent to a friend. Opaque, replaces an earlier copy of the same route. |
| **Planned ride** | A ride one rider plans ahead: title, start time, meeting point, optionally their own saved-route id and a note. Visible to its owner and the riders they invited, nobody else. Each invitee holds one invitation carrying their answer. |
| **Group** | One entity with two *kinds*: a **convoy** (a live ride together, ephemeral) and a **circle** (a standing "who's where" map, persistent). Membership is the access gate for every live feature. |
| **Circle place** | A named point with a radius, owned by one member, shared into one circle. |
| **Arrival/departure event** | A record that a member entered or left a circle place. Detected on the device; the service records and fans out. |
| **API key** | A read-only credential for a dashboard. The one credential this service issues. |

## 4. Accounts

### 4.1 Where identity lives

Registration, sign-in, sign-out, password reset, lockout and who may register
are **the realm's**, not this service's. There is no sign-in endpoint here, no
password anywhere in this schema, and no invite-code system. The service only
ever sees a token the realm minted.

[`docker/dev/config/keycloak/REALM.md`](../docker/dev/config/keycloak/REALM.md)
records how the realm is configured and which of the old server's rules each
setting carries forward.

### 4.2 Token requirements

A token is accepted when it:

- names the configured issuer **exactly** (`Idp:Authority`, not a prefix match);
- carries the configured audience (`detour-api`);
- carries a subject, and a `preferred_username` matching
  `^[A-Za-z0-9_.-]{3,24}$`.

The handle requirement is load-bearing rather than cosmetic: it is what other
riders search for when adding a friend, and a realm that permits an email
address as a username produces accounts this service refuses to provision.

### 4.3 Provisioning on first sight

The first request bearing a token for an unseen subject **creates** the local
account. There is nothing to call and nothing to confirm; a rider who signs in
on a new deployment simply exists there. Handle and address are refreshed from
the token on later requests, so a change made in the realm propagates without a
second mechanism.

Deleting the account here and removing the rider from the realm are two separate
acts. Doing only the first leaves them able to sign in and start again; doing
only the second leaves their data here.

### 4.4 Own profile

A rider can read their own handle, address, fog-sharing preference, aggregate
stats and badge map, and can set the fog-sharing preference.

A rider can also delete their own account (issue #700). It is the same cascade
as an administrator's delete (§13), and is allowed for an administrator too —
the role lives in the realm, so nobody is locked out. The realm user is not
removed: this backend holds no realm admin credential. When
`AccountDeletion:WebhookUrl` is set, the realm subject and handle (no address)
are posted there once the delete has committed, so the realm's administrator
can remove the sign-in. Best effort: an unreachable or failing webhook is
logged, never a failed delete. Until the realm user is removed, signing in again
starts a new, empty account.

A signed-in rider's HERE traffic key (issue #802) is stored on their account,
encrypted with the server's Data Protection key ring (purpose
`Detour.HereTrafficKey.v1`). The operator holding the ring can decrypt it; a
database dump without the ring cannot. It is never part of the profile, the
sync payload, a log line or an administrator view, and it goes with the account
when the account is deleted.

- `GET /api/me/here-key` — `200 {"key":"…"}`, or `204` when none is stored. A
  stored key that no longer decrypts (ring lost or replaced) answers
  `200 {"key":null,"unreadable":true}` and stays stored until the next `PUT` or
  `DELETE` overwrites it; a phone still holding the key puts it back.
- `PUT /api/me/here-key` `{"key":"…"}` — `204`. Trimmed, then 1 to 256
  characters, else `400`.
- `DELETE /api/me/here-key` — `204`, whether or not a key was stored.

A server older than this answers `404`; a client treats that as "this server
does not sync keys" and keeps the key on the phone.

## 5. Device synchronisation

One capability performs a **bidirectional merge** of everything the device
holds and returns the merged result. It is idempotent: syncing twice with the
same input yields the same state.

Accepted from the device (all optional):

| Payload | Merge rule |
|---|---|
| Trips | Keyed on (owner, start instant). A re-upload **replaces** the stored copy, so an edit — a corrected vehicle mode — propagates rather than being ignored. |
| Deleted trips | Start instants the device has deleted. The stored trip is removed and a **tombstone** (start instant, deleted-at) is kept in its place (#778). A trip whose start is tombstoned — in this request or any earlier one — is never stored again, so a second device still holding it cannot bring it back by uploading it. The ride's location goes too (#780): the track points in its `[start, end]` window, and every trace line with a point in that window. A line straddling the window is replaced by one line per run of at least two surviving points. A ride with no recorded end has no window and keeps its points, except a ride tombstoned before #895 deployed: a once-only server pass gives it one inferred window, from its start to its last point before a gap longer than `DetourLimits.DeletedRideGap` (5 min, the app's stationary auto-end), the next ride's start, or 48 h. It needs a point within 5 min of the start, and runs under the same per-rider lock as a sync. |
| Deleted trip windows | The `[start, end]` of each ride the device deleted and knew the end of, re-sent on every sync (#877). Each also counts as a deletion of its start. It removes the ride's location the same way when the server has no row for the ride, and whenever a stored sample is inside it, so a line arriving after the deletion goes too. A window past `DetourLimits.MaxDeletedRideWindow` (48 h) or ending before it starts removes no location, and neither does a deleted row with such a span: wall-clock times can make a ride look years long, and removing that span would take later rides with it. A ride deleted before the device recorded windows has none: with its row also gone, nothing says where it ended. If it was tombstoned before #895 deployed, the inferred window in the row above removes it; otherwise its location stays. |
| Traces | Deduplicated on content. A genuinely new line is additionally unpacked into track points; a line already held is not re-unpacked, because every sync re-sends the whole history. A line removed with a deleted ride leaves a **trace tombstone** (its content hash, deleted-at; no positions) and is ignored on upload, so a device still holding it cannot bring it back; absent from the response, it drops off that device too. |
| Saved places | Keyed on the client-assigned identifier; a rename replaces the stored copy. |
| Saved routes | Keyed on the client-assigned identifier, each with the instant it was last edited (`editedAtMs`, #909). The **newest** stamp wins; an equal stamp replaces the stored copy. An upload without a stamp counts as 0, so it replaces only an unstamped copy and never undoes an edit stamped elsewhere (the web planner, #636). |
| Deleted saved routes | Identifiers the device has deleted, re-sent on every sync. The stored route is removed and a **tombstone** (identifier, deleted-at) is kept in its place (#909). A route whose identifier is tombstoned — in this request or any earlier one — is never stored again, so a device still holding it cannot bring it back. A deleted identifier cannot be reused for a new route. |
| Badges | The **earliest** earned instant wins, so a reinstall cannot move a date forward. |
| Ride titles | Keyed on (owner, start instant), each with the instant it was edited. The **newest** edit wins, a tie keeps the stored copy, and an empty title is kept as a tombstone so a cleared rename does not come back from a device still holding the old one. |
| Aggregate stats | Absent means "no update", not "clear" — a client that syncs only trips must not blank the numbers its friends read. |
| Fog-sharing preference | Absent means "leave it alone", so an older client cannot silently flip the setting. |

Validation:

- Every trip and saved place is validated **before anything is written**: one
  malformed entry fails the whole sync rather than leaving a partial import.
- Aggregate stats are filtered to a known key list and to finite numbers only,
  so nothing arbitrary can be pushed into a payload other people read. The keys
  are: total distance, top speed, longest single trip, maximum lean angle,
  municipalities visited, best coverage percentage, trip count.
- Badge identifiers must match a fixed pattern (a lowercase family, an
  underscore, the tier threshold — `dist_100000`) and are capped per account.
- A trace point contributes a track point only if it carries at least a position
  and an instant. Older two-element points still draw fog but have no instant to
  hang on, and are skipped rather than stored with a made-up time. Individual bad
  readings are dropped point by point — one broken sample must not cost the whole
  ride.

Returned: the merged union of trips (newest first), traces, badges, saved
places, saved routes and ride titles, plus every deleted trip's start instant
and every deleted saved route's identifier. A device adds those to its own
tombstones, which drops its copy of each ride or route and stops it uploading
them; an older client that ignores those fields still loses the ride or route,
because the server no longer returns it.

### 5.1 Saved routes one at a time

The web planner (#636) reads and writes the same saved-route rows as the sync
merge, one route at a time (#912), under the same rules:

- **List** returns the caller's route documents exactly as stored, ascending by
  identifier. Deleted routes are not listed.
- **Put** stores one route document under its identifier. Stricter than sync,
  which takes whatever a phone holds: the document's own identifier must be the
  one it is stored under, it needs an edit stamp above 0, at least two stops (a
  phone drops a route with fewer) and a mode (any name: a phone reads one it
  does not know as a car), and the route payload cap. A breach is a **400**. The
  newest stamp wins as in sync; a stamp older than the stored copy's is a
  **409** carrying the stored copy, so a phone's newer edit is never
  overwritten. A tombstoned identifier is a **410** and is not stored again.
- **Delete** removes the stored route and keeps a tombstone, exactly as a
  deletion uploaded by sync, so every device drops the route on its next sync.
  Idempotent, including for an identifier never stored.

Both writes take the same per-rider lock as a sync, so a planner write and a
phone's merge of the same route run one after the other.

## 6. Friends

- **Request** by handle. Requesting someone who already requested you accepts
  them. Requesting an existing friend is a no-op. Self-friending is refused.
  Requesting someone who has declined you is refused with the same error as an
  unknown handle — the retry cannot tell "declined" apart from "no such
  rider." Requesting someone *you* previously declined settles the friendship
  immediately, the same as any other mutual request.
- **Respond** accepts or declines a *pending incoming* request. The requester
  cannot accept — or decline — their own. A decline is durable: the pair stays
  on record as declined rather than being deleted, so the requester's repeat
  attempts keep being refused instead of quietly creating a new pending
  request each time.
- **Remove** ends the friendship and, in the same operation, deletes every route
  shared between the two people **in either direction**, and each one's
  invitation to the other's planned rides ([§8.1](#81-planned-rides)). This is also how a
  decline is undone — only the rider who declined can call it on that pair,
  after which the other rider can request again normally.
- **List** returns one set of riders, each carrying their account id, their handle and
  which relation it is — accepted friend, incoming request, outgoing request, or a
  request the caller declined. The declined relation is asymmetric: it appears only for
  the rider who declined, never for the rider who was declined, which is what keeps a
  decline invisible to the person it happened to. The id is the identity; the handle is
  a label and a search key, never something a client compares to decide whose data it
  is looking at.
- **Friend stats** returns, for accepted friends only, their handle, aggregate
  stats and badge map, sorted by total distance descending. This is the only
  capability that returns another rider's data at all, and it reads nothing but
  those aggregates.

## 7. Fog sharing

- A single per-rider preference, off by default.
- **Reading shared fog requires the caller to be sharing too.** Turning sharing
  off both stops contributing and stops receiving — that reciprocity is what
  makes the trade legible.
- Returns the union of accepted friends' trace lines, **unattributed** (it is a
  map, not a per-friend history), filtered at read time to friends who are
  currently sharing, so revoking takes effect on the next request.
- Lines go out as **geometry only**: each point is reduced to latitude and
  longitude. The stored instant, speed and lean never leave the owner's account
  this way — with them the map would be the friend's trips.

## 8. Shared routes

- **Share** sends one route to one accepted friend. The friendship is re-checked
  on every share, so a route cannot be pushed to someone unfriended a moment ago.
- Self-sharing is refused.
- A route must be an object with a numeric, finite identifier and **at least two
  stops**, and must serialise within the payload cap.
- Re-sharing the same route replaces the recipient's earlier copy rather than
  duplicating it. The key includes the sender, so two friends sharing routes that
  happen to carry the same client-side identifier do not collide.
- A **write cap per (recipient, sender) pair** is enforced at share time, oldest
  dropped. Scoping it per pair rather than per recipient means one chatty friend
  can only ever push out their *own* older shares, never crowd a quieter friend's
  routes out of your inbox.
- **Inbox** returns routes addressed to the caller, newest first, capped. The
  sender is a rider reference — account id and handle — set from the
  authenticated sender, never read out of the stored payload.
- **Delete** removes one shared route if the caller is *either* side of it — the
  recipient dropping it, or the sender un-sharing it.

### 8.1 Planned rides

A ride planned ahead (#633), so friends can say whether they are coming before
anyone starts a convoy.

- **Create** makes the caller the owner. A ride has a title, a start instant, a
  meeting point (position and an optional label), optionally the owner's own
  saved-route identifier — opaque here, meaningless outside the owner's device —
  optionally the route itself, and an optional description. Nobody is invited yet.
- **The route travels on the ride** (#757). It is the same document a share
  carries ([§8](#8-shared-routes)): at least two stops, the same size cap, and
  everything but the identifier and the stops stored as sent. Every invitee reads
  it with the ride, circle members who are not the owner's friends included — a
  share could not reach them. It is a copy: editing the saved route on the
  owner's device changes nothing here until the owner edits the ride.
- **There is no time-window rule.** The start instant is what invitees are told,
  not a gate: the owner may start the ride whenever they like, and past rides are
  still listed and readable.
- **Edit** replaces every field — an edit without a route detaches it — and
  keeps the invitations and their answers.
  **Delete** removes the ride and every invitation with it. Both are owner only.
- **Invite** (owner only) takes riders, circles, or both. Each rider must be an
  accepted friend of the owner or an accepted member of a circle the owner is an
  accepted member of; a circle expands to its accepted members at that moment,
  and someone joining the circle later is not added to a ride already planned.
  Relationships are re-checked on every invite. One rider who may not be invited
  refuses the **whole** request, rather than inviting some and leaving the client
  to work out which. Inviting someone already asked keeps their answer.
- An invitation starts **pending**. The invitee answers **going**, **maybe** or
  **declined**, and can change the answer until the ride is deleted. Declining
  keeps the invitation, so the owner sees who said no. The owner holds no
  invitation to their own ride and has nothing to answer.
- **List** returns rides the caller owns or is invited to, soonest start first,
  each with the owner, every invitee and their answer, and the caller's own
  answer (none for the owner).
- **Visibility.** A rider who neither owns nor is invited to a ride gets the
  same not-found for every operation on it as for an id that does not exist, so
  ride ids cannot be probed. An invitee who tries to edit, delete or invite is
  refused as forbidden — they can already see the ride, so that leaks nothing.
- Unfriending removes the invitation each side holds to the other's rides
  ([§6](#6-friends)); the rides stay with their owner. Leaving a circle does not
  remove an invitation already sent through it.
- Reminders before the start are not part of this slice.

| Operation | Request | Refusals |
|---|---|---|
| Create | `POST /api/planned-rides` | 400 invalid field |
| List | `GET /api/planned-rides` | — |
| Read | `GET /api/planned-rides/{id}` | 404 |
| Edit | `PUT /api/planned-rides/{id}` | 400, 403 invitee, 404 |
| Delete | `DELETE /api/planned-rides/{id}` | 403 invitee, 404 |
| Invite | `POST /api/planned-rides/{id}/invitations` with `riderIds` and/or `circleIds` | 400 not a friend or circle member / not in that circle, 403 invitee, 404 |
| Answer | `PUT /api/planned-rides/{id}/rsvp` with `answer` | 400 bad answer or caller is the owner, 404 |

Instants on the wire are epoch milliseconds (`startsAtMs`, `createdAtMs`), and
answers are lower-case (`pending`, `going`, `maybe`, `declined`). The OpenAPI
document carries the full body shapes.

## 9. Groups: convoys and circles

Convoys and circles are the same entity distinguished by kind. Shared behaviour:

- **Create** with a name within the length bounds; the creator joins
  automatically as an accepted member.
- **Invite** requires the caller to be an accepted member *and* an accepted
  friend of the invitee. This is what makes membership mean "granted access"
  rather than an open room. Inviting an existing member returns that member's
  current status.
- **Respond** accepts or declines a pending invitation.
- **Leave** removes the membership, deletes the leaver's shared places and last
  known position for that group, and drops any live connection they still hold on
  it, immediately.
- **List** returns the caller's groups of one kind, each with its owner's
  account id (`ownerId`; for a convoy, the host) and its members and their
  statuses. Every member sees the owner, not only the owner, so a client can
  offer host-only actions to the host alone. Each member carries both their account id and their handle —
  the only one of this group of payloads that does, which is what lets
  positions, places and presence events below name a rider by id alone and
  leave the display label to be resolved from here. (The friends list in
  [§6](#6-friends) and the shared-route inbox in [§8](#8-shared-routes) also
  pair an id with a handle; "only" here means only among a group's own
  membership/position/place/event family.)
- A group id that does not exist and a group the caller is not a member of
  produce the **same** answer, so identifiers cannot be enumerated.

Differences:

| | Convoy | Circle |
|---|---|---|
| Lifetime | Deleted when the last member leaves | Persists while one member remains, and while alone |
| Size cap | None | 15 members |
| Pause switch | Not applicable | Per member, per circle |
| Position persistence | Never stored; live only | Latest fix per member, overwritten in place — no history, no trail |
| Voice (push-to-talk) | Allowed: Opus over binary frames, to opted-in members, see [§11.3](#113-voice) | **Rejected** |
| Destination voting | Allowed | **Rejected** |

### 9.1 Circle pause

- A member can pause and resume sharing within one circle. Per person, per
  circle.
- Pausing is enforced on **both** paths: live frames are dropped at the relay,
  and the paused member is excluded from position reads even though their last
  fix row may still exist.
- Asking to pause a *convoy* is answered as "not found" rather than "not
  applicable", so the capability cannot be used as a second way to ask what kind
  a group is.

### 9.2 Circle position, low cadence

- A member can upload a single position with an accuracy radius and an instant
  without holding a live connection open. Circles update on the order of minutes;
  that does not justify an all-day socket.
- The same fix is relayed to every circle **and convoy** the caller shares with
  someone, and stored only for circles they are currently sharing with. A convoy
  never stores one.
- Reading returns the latest position of every accepted **and currently sharing**
  member, identified by account id alone — no handle. The caller already holds the
  member list from §9's List, which is the one place a handle is attached to that id.
- Positions must be finite and in range; garbage is refused rather than stored,
  because a stored non-number breaks every map that later reads it.

## 10. Circle places and presence events

### 10.1 Places

- A member shares a place into a circle they belong to. The place is
  rider-owned, opaque apart from an identifier, a name and a radius.
- Radius must be greater than 0 and at most 50 km; payload and name are bounded.
- Re-sharing the same place replaces the earlier copy.
- **Write cap per (circle, owner)**, oldest dropped.
- Listing a circle's places is membership-gated and returns every member's places
  with their owner's account id attached, not a handle — the same member list §9's
  List already returned is where that id resolves to a label.
- Only the owner can delete a place. Leaving the circle deletes all of theirs.

### 10.2 Arrival and departure

- Geofence transitions are decided **on the device**. The service records the
  result and fans it out; it never evaluates geofences itself.
- An event is an arrival or a departure, for one place, at one instant.
- **Newest-N retention per circle**, so one chatty member cannot grow the feed
  without bound.
- Reading returns a circle's recent events since a caller-supplied instant,
  **including the caller's own** — that is a requirement, not an oversight. The
  rider who triggered it is named by account id, the same as everywhere else in
  this section.
- A best-effort place name is attached for wording notifications. Place
  identifiers are client-assigned and only unique per (circle, owner), so the
  lookup takes the most recent match and never multiplies one event into several.
- A live frame is emitted to the rest of the circle **after** the record is
  durable, so a peer that reacts by re-reading the feed can never find nothing
  there.
- There is deliberately **no push-notification integration** — no device tokens,
  no vendor push service. Catch-up is by polling the feed.

## 11. Live relay

A persistent duplex channel alongside the request/response API, at `/api/live`,
authenticated with the same rider token on the upgrade request. It is an
ordinary endpoint on the ordinary port, not a second listener.

### 11.1 Connection model

- **One connection, many groups.** Someone in a circle all day who also starts a
  convoy for a ride needs both live at once, so joining *adds* a membership
  rather than replacing it.
- Joining requires an accepted membership of that group, re-checked on every join
  frame rather than cached from an earlier one.
- A second connection for the same rider in the same group closes the first,
  rather than leaving a ghost that keeps receiving forever.
- **A group's kind is re-checked per frame** for anything kind-restricted, not
  resolved once at join time. Stricter than caching it, and it costs nothing.

### 11.2 Frames

Client to server:

| Type | Groups | Rules |
|---|---|---|
| `join` | any | Must be an accepted member. Names the group. |
| `location` | any | Position must be finite and in range; heading and speed are optional and silently dropped if out of range. Relayed to every other member of every group the sender shares with them. In a **circle** it also overwrites the sender's stored last fix. Dropped entirely if the sender has paused. Deliberately carries **no** group id — one fix is one fix, and fanning it out per group is the relay's job, not the phone's. |
| `spin_offer` | **convoy only** | 1–3 candidates, each with a valid position and optional distance, duration and name. One invalid candidate voids the whole frame rather than silently relaying a shorter list. |
| `spin_vote` | **convoy only** | Index 0–2. Anything else is dropped rather than relayed as a vote for a candidate that was never offered. |
| `break_request` | **convoy only** | Any member. Position must be valid; relayed to every other member. Not stored. |
| `ptt_start` / `ptt_end` | **convoy only** | Only from a connection that opted into voice on `join`; see [§11.3](#113-voice). Dropped, never answered with `error`. |
| `regroup_pin` | **convoy only**, **host only** | Sent by anyone but the convoy's owner it is dropped, not answered with `error` (which closes the client's socket). A set needs a valid position and a label of at most 80 characters; `clear: true` removes the pin. |

Server to client: `joined`, `error`, `positions`, `left`, `place_event`, and the
relayed `spin_offer`, `spin_vote`, `break_request`, `regroup_pin`, `ptt_start`
and `ptt_end`, plus binary voice frames ([§11.3](#113-voice)).

**`regroup_pin` is the one piece of convoy state the relay holds.** It keeps the
latest pin per convoy in memory, sends it to a rider right after their
`joined`, replaces it on a new pin, drops it on a clear, and forgets it when the
convoy ends (its last member leaves). A pin is a standing instruction rather
than an event: a rider back from a tunnel must still learn where to regroup. A
server restart loses it.
`place_event` is server-originated only — a client cannot cause one by sending
it, which is why there is no inbound counterpart.

Wherever one of these frames names a rider — a peer inside `positions`, or the
subject of `left`, `spin_offer`, `spin_vote`, `break_request`, `regroup_pin`,
`ptt_start`, `ptt_end` and `place_event` — the field is an
account id, never a handle. The JSON keys carrying it did not change when this
moved (`u` on a peer, `user` everywhere else); only the type behind them did.

The wire format of each frame, key by key, is documented with the feature it
serves in
[CIRCLES_AND_CONVOYS.md §6](CIRCLES_AND_CONVOYS.md#6-the-live-relay-on-the-wire).
That table and `LiveFrames.cs` are the two halves of one contract.

A **`spin_offer` carrying three candidates means "vote on these"; one candidate
means "this won"**. The relay treats both identically and holds no round state;
the convention lives in the clients, and the single-candidate closing frame is
what stops a convoy splitting across two destinations.

### 11.3 Voice

Push-to-talk is **convoy only**, carried as Opus packets in binary WebSocket
frames, relayed and never stored or logged. The server never decodes Opus.

- **Opt-in.** `join` takes an optional `"voice":"opus1"`. A connection that
  never sent it on any join gets no voice traffic at all — no binary frames, no
  `ptt_start`/`ptt_end` — and its own `ptt_start` is dropped. (The shipped iOS
  client throws on a binary frame and has a talk button that sends `ptt_start`
  with no audio.)
- **`ptt_start` `{type, groupId}`** opens a talk session: one database check
  (accepted membership, and the group's kind allows voice), and the convoy's
  accepted members are read once, here. Relayed as
  `{type:"ptt_start", user, groupId}` to the other opted-in members joined to
  that convoy. For a circle it is **dropped silently**, not answered with
  `error`, which would make the client hang up.
- **The session ends** on `ptt_end` `{type, groupId}`, on the socket closing,
  on a reconnect replacing the socket, or on the rider losing that membership
  (leave, removal, or the revocation sweep, §11.4). Each sends
  `{type:"ptt_end", user, groupId}` to the opted-in members.
- **Binary frame up:** `0x01` (voice v1) · 16-byte groupId · 1–6 Opus packets,
  each `u16` big-endian length (≥ 1) + bytes. Ids are RFC 4122 byte order
  (`00112233-4455-6677-8899-aabbccddeeff` → `00 11 22 … ff`), not .NET's
  mixed-endian `Guid.ToByteArray()`.
- **Binary frame down:** `0x01` · 16-byte groupId · 16-byte sender id · the same
  packet block, untouched. Sent only to session members that are connected,
  joined to the convoy, opted in, and not the sender.
- A binary frame with the wrong version, a groupId other than the open
  session's, lengths that do not add up exactly, more than 4 KiB, or no open
  session is **dropped silently**; the socket stays open. No database work per
  frame.
- Voice has its own inbound budget (burst 30, 15 frames/s), separate from the
  JSON frames', so a talker cannot starve their own positions. Over-budget
  frames are dropped without a log line.

Raw PCM base64'd into JSON, the old format, cost roughly 40 KB/s per talker per
listener; Opus is what made it worth bringing back. Clients read whether they
offer it from a shared feature flag so the two apps cannot disagree about it.

### 11.4 Revocation

Prompt, and surviving process boundaries:

- Leaving a group drops that connection's membership instantly.
- A periodic sweep re-validates every open connection against stored state, so a
  membership revoked out of band is disconnected within seconds.
- Each (group, member) pairing is validated independently: a connection can go
  stale in one group and stay valid in another, and is closed only once it holds
  no valid membership anywhere.

Degradation: if the live channel cannot start, everything else — group creation,
invitations, membership management, low-cadence circle positions, the presence
feed — keeps working. Only live position and voice go away.

## 12. Read-only dashboard API

A separate read surface, authenticated by API key rather than by a rider token,
intended for a home-automation dashboard. The key may be a header (for polling
sensors) **or** a query parameter (an embedded frame cannot send a header). Every
capability reads only the key owner's own data.

| Capability | Returns |
|---|---|
| Stats | Lifetime aggregates, corrected where the service knows better; ride count; badge map; and a **badge catalogue** scoring every defined badge, earned or not, so a card can show progress toward the next tier without knowing the tiers. |
| Rides | Rides newest first, each with start and end, mode, distance, top speed, peak lean, peak g-force and point count. |
| Ride geometry | One ride as geographic features — a segment per band, each carrying the speed and lean recorded there, because a single line can only be one colour and colouring by lean is the point. No ride named means the newest ride, so a polling sensor needs no second request to discover "latest". |
| Traces | The caller's own trace lines, positions only, optionally thinned, for an all-rides heatmap. |
| Coverage | Every trace as one aggressively-thinned geometry plus a per-cell visit heat banding. Simplification runs per line so one long trace cannot eat the whole budget; the point budget is a **total across all lines**, not per line. |

Behavioural rules:

- **Corrections the service is better placed to make**: ride count comes from the
  trips actually held, not the device's figure; peak lean is reported as
  *unknown* rather than zero when nothing has ever recorded a lean, because
  "never measured" and "rode upright" are different answers. Where both the
  device figure and the recorded points have a value, the deeper one wins.
- **Ride windows.** A trip that never recorded an end still has points. It is
  given the longest plausible window (24 hours) but cut short at the start of the
  next trip, so an unended ride cannot swallow the ride after it — and its speed
  and lean peaks with it.
- Simplification is tolerance-based in metres and corrects for longitude covering
  less ground away from the equator, so a tolerance means the same thing
  north–south and east–west.
- Dropping a point during simplification must not drop the extreme value it was
  carrying — the overlays look back at what the raw track held between two kept
  points.
- Results are briefly cached, because a dashboard re-renders far more often than
  a ride changes.
- Every numeric parameter is clamped to a sane range. A junk parameter is a
  client error, never a server fault, and never a refusal: a dashboard URL gets
  typed by hand into a config file.

**The service renders no pages.** Geometry is served as JSON and drawing it is
the dashboard's job — see
[`server/homeassistant/README.md`](../server/homeassistant/README.md).

### 12.1 Badge catalogue

The tiers are product content:

| Family | Measured on | Tiers |
|---|---|---|
| Distance | Total distance | 100 km, 500 km, 1 000 km, 5 000 km, 10 000 km, 25 000 km |
| Top speed | Top speed | 100, 130, 160, 200, 250 km/h |
| Single ride | Longest single trip | 100 km, 250 km, 500 km |
| Places | Municipalities visited | 3, 10, 25, 50 |
| Coverage | Best coverage percentage | 10, 25, 50, 100 |

Each entry reports its threshold, the rider's current value, when it was earned
(if it was), and progress toward it.

## 13. Administration

Gated on the `detour-admin` realm role, carried by a realm token. That is
usually an ordinary rider's; the problem-report endpoints below also take a
Keycloak service account's (the loop host's `client_credentials` token), which
has no rider row and is never provisioned as one — its username would fail the
handle rule (§4.2), and those endpoints never look the caller up. There is no
separate admin credential, no admin session, and no browser dashboard: creating accounts, resetting passwords, granting the role and locking
an account out are realm operations, done in the Keycloak console against the
realm's own audit trail.

What remains is what the realm cannot know — how much a rider stored here, and
removing it — plus the feature flags (§15.10), which are server state rather
than anything a rider stored:

| Action | Rules |
|---|---|
| Overview | Per account: handle, address, administrator flag, fog-sharing flag, created and last-seen instants, **counts** of trips, traces, badges and dashboard keys, and total distance. No trip, trace, place or route content is readable, and no capability exists that would make it readable. |
| Delete an account | Refused for the caller's own account. Deletes the account **and every row it owns**: trips, trip, trace and saved-route tombstones, ride titles, traces, points, shortcuts, badges, friendships, group memberships, shared routes, circle places, keys, feature-flag overrides and problem reports. A circle or convoy the account owns is not one of those rows: the account leaves it first, so it passes to the longest-standing accepted member as on leaving, and it is deleted only when no accepted member is left to take it (#964). Removing the rider from the realm is a separate act. |
| Revoke dashboard keys | All API keys for one account — the lost-device remedy for the one credential the realm does not issue. Does not touch the rider's session, which is the realm's to end. |
| Feature flags | `GET /api/admin/flags` lists every default (with when it last changed) and every per-account override with the account's id and handle. `PUT /api/admin/flags/{key}` with `{"enabled": …}` sets a default, creating the flag; `DELETE` removes it and its overrides. `PUT`/`DELETE /api/admin/flags/{key}/accounts/{accountId}` sets or removes one account's override; the flag and the account must exist (404), `accountId` being the id the overview returns. A key that doesn't match §15.10's pattern is a 400. Flags are not rider content, so invariant 9 still holds. |
| List problem reports | `GET /api/admin/problem-reports?filed=false&limit=50&after=<id>`, oldest first (§15.11). The full report — device, note, stack trace, event log — with no user id or username; `reporter` stands in for the account. |
| Mark a report filed | `POST /api/admin/problem-reports/{id}/filed` with `{"issue": "<https URL>"}`, once the loop host has opened its redacted public issue. |

Role changes take effect on the next token the realm issues, which is the
15-minute access-token lifetime rather than the next click.

## 14. Out of scope

Two adjacent self-hosted services are **not part of this backend** — the app
calls them directly, not through the API, so that boundary is unchanged.
`docker/prod/` now ships them as optional compose overlays
(`docker-compose.routing.yml`, `docker-compose.search.yml`); they run as separate
containers on their own upgrade cadence, and the API neither proxies nor depends
on them. See [`backend/INSTALL.md`](../backend/INSTALL.md#routing-and-search) for
what each costs to run and [ARCHITECTURE.md](ARCHITECTURE.md#every-service-and-what-it-is-for)
for what breaks in the app without them.

| Service | Function |
|---|---|
| Routing engine (GraphHopper) | Curvy motorcycle round trips, plus car routes, from an offline map extract |
| Geocoder (Photon) | Address and place search, self-hosted so it is fast, private and not rate-limited |

What the app requires of the routing engine, since a self-hoster's GraphHopper
is configured outside this backend:

- Profiles named `car` and `moto`; the app sends the name as `profile`.
- Encoded values for the request-time rules the app sends, read from `/info`
  before any rule goes out: `toll`, `surface` and `road_environment` for the
  avoid options (#586), and `road_class` plus `curvature` for the curvy A→B
  presets (#650). A missing value turns the option off in the app rather than
  failing the route.
- Curvy presets (fast, balanced, twisty) are custom-model priority rules sent
  as `custom_model` in `POST /route` with `profile: moto` and
  `"ch.disable": true`; fast sends no rules and stays a plain `GET /route`. The
  rules and how to try them by hand are in
  [`docker/prod/README.md`](../docker/prod/README.md#curvy-routing-presets) and
  [`docker/prod/config/graphhopper/presets/`](../docker/prod/config/graphhopper/presets/).

Also deliberately absent, and a **new** decision rather than a port if it is ever
added: mobile push notifications. No device tokens, no vendor push service
anywhere in the system.

Deferred rather than dropped: **voice on the clients** (the relay carries it,
[§11.3](#113-voice)), **background
jobs** (every retention cap is enforced at write time, where the row that would
exceed it is created, so there is nothing for a sweep to do), and an **audit
trail** — the obvious next security addition.

## 15. Cross-cutting behaviour

### 15.1 Transport and payloads

- Requests may be compressed; responses are compressed when the client says it
  can decode them and the payload is worth it (a full trip-and-trace history
  compresses roughly ten to one).
- Request bodies are bounded, and **the decompressed size is bounded too** — a
  compression bomb is small enough to pass the first check, which is why the
  second exists.

### 15.2 Rate limiting

Token buckets, chained so one caller cannot exhaust everyone else's budget:

| Tier | Keyed on | Why it is separate |
|---|---|---|
| Per address | Client IP | The cheap first gate, and the only gate anonymous traffic meets |
| Per rider | Authenticated account | One rider's runaway client does not throttle the rest |
| Per dashboard key | The key itself | Smaller than a rider's: otherwise a runaway dashboard poll throttles the owner's own phone and starves their other keys |
| Anonymous | Client IP, on endpoints reachable without a token | Deliberately tiny — the old server capped auth attempts at 10 per 5 minutes per address, and the realm's own brute-force detection is the other half of that promise |

The client address is taken from a proxy header **only when the deployment is
explicitly configured to trust one**; otherwise anyone could reset the limiter
per request by spoofing it. Naming a proxy under `ForwardedHeaders:KnownProxies`
or `ForwardedHeaders:KnownNetworks` trusts exactly one hop, so the address is the
one the nearest trusted proxy reported rather than the furthest entry a caller
managed to prepend. See
[`backend/INSTALL.md`](../backend/INSTALL.md#behind-a-reverse-proxy).

### 15.3 Errors

- Failures are values, not exceptions: domain methods return a result carrying a
  validation key, and the global handler renders it as a localised 400.
- Internal faults never leak a stack trace or internals to the caller.
- A malformed request is a client error, not a server fault. In particular,
  non-finite numbers (infinity, not-a-number) survive JSON parsing and are
  rejected explicitly at every numeric boundary rather than blowing up later.
- Existence and permission are deliberately conflated where enumeration would
  otherwise be possible (group identifiers especially).

### 15.4 Health

`/api/health` is unauthenticated on purpose, so an orchestrator can probe it, and
answers with a per-dependency breakdown: Postgres is critical, Redis is
degraded-only.

### 15.5 Capabilities

`/api/capabilities` is unauthenticated, for the same reason `/api/health` is: a
client needs it *before* it can hold a token, because one of the things it
answers is which realm mints them.

```json
{
  "schema": 1,
  "features": ["idp-discovery", "push-android", "routing-discovery", "geocoder-discovery", "cameras-discovery", "speedlimits-discovery", "roads-discovery", "municipality-discovery", "pois-discovery"],
  "idp": { "issuer": "https://idp.example/realms/detour" },
  "routing": { "baseUrl": "https://example.com/gh" },
  "geocoder": { "baseUrl": "https://example.com/photon" },
  "cameras": { "baseUrl": "https://example.com" },
  "speedLimits": { "baseUrl": "https://example.com" },
  "roads": { "baseUrl": "https://example.com" },
  "municipality": { "baseUrl": "https://example.com" },
  "pois": { "baseUrl": "https://example.com" }
}
```

`features` is where a deployment states what it was actually configured to do,
which is not the same question as what this software supports:

| Feature | Present when |
|---|---|
| `idp-discovery` | Always. |
| `push-android` | An FCM gateway is configured — `Notifications:FirebaseCredentialsPath` is set and loaded. |
| `push-ios` | An APNs gateway is configured — the four `Notifications:Apns*` keys are set and the `.p8` loaded. |
| `routing-discovery` | `Routing:BaseUrl` is set. |
| `geocoder-discovery` | `Geocoder:BaseUrl` is set. |
| `cameras-discovery` | `Camera:BaseUrl` is set. |
| `speedlimits-discovery` | `SpeedLimit:BaseUrl` is set. |
| `roads-discovery` | `Road:BaseUrl` is set. |
| `municipality-discovery` | `Municipality:BaseUrl` is set. |
| `pois-discovery` | `Poi:BaseUrl` is set. |

The two push strings are per-platform rather than one `push`, because having
Firebase credentials and no APNs key is an ordinary state and an iOS client must
not read Android's answer as its own. `routing`, `geocoder`, `cameras`,
`speedLimits`, `roads`, `municipality` and `pois` are configured the same way —
independently, all blank by default — because a self-hoster routinely runs
some of these and not the others.

`routing`, `geocoder`, `cameras`, `speedLimits`, `roads`, `municipality` and
`pois` are absent, not present with a blank `baseUrl`, when their env keys
(`Routing__BaseUrl`, `Geocoder__BaseUrl`, `Camera__BaseUrl`,
`SpeedLimit__BaseUrl`, `Road__BaseUrl`, `Municipality__BaseUrl`, `Poi__BaseUrl`)
are unset — the same "absent means not announced" rule `idp` does not get to
use only because a realm is mandatory. Unlike `idp.issuer`, a client is not
free to trust any of them verbatim: each is server-supplied and moves rider
data (a destination typed into search, an origin/destination pair sent for a
route) or a network request (the bbox fetch for `/api/cameras`,
`/api/speedlimits`, `/api/roads` or `/api/pois`, or the point lookup for
`/api/municipality`) to wherever it names, so the client validates it — HTTPS
only, and a host that differs from the API's own asks the rider before it is
used. See `RoutingServer.kt`'s discovery pair in `shared/` for the mirror of
the `idp.issuer` discovery this reuses the shape of, extended with that
consent step; `SpeedCameras.near`, `RoadRoulette.speedLimitWays`,
`RoadRoulette.fetchRoads`/`RoadTypeTracker.fetchWays`, `MunicipalityStore.fetch`
and `PoiRoulette.randomPoi` (also `shared/`) are `cameras`'s, `speedLimits`'s,
`roads`'s, `municipality`'s and `pois`'s equivalent callers.

They exist because a client cannot work this out for itself. An Android build
with a `google-services.json` baked in registers a token successfully against a
server that has no Firebase key and will never send to it — see
`CircleNotifyService.pushCovers` for what that costs if the client guesses.

`idp.issuer` is `Idp:Authority` verbatim — the same string §4.2 requires as
`iss`, exactly and not as a prefix. Stating it unchanged is what makes it
impossible for a deployment to advertise a realm whose tokens it would then
refuse.

Two rules make the document usable by clients both newer and older than the
server, which matters because anyone self-hosting updates on their own
schedule and there is no coordination point with the app:

- **Unknown is ignored.** A client skips feature strings and fields it does
  not know. An old app against a new server reads what it recognises and
  behaves as it did.
- **`schema` bumps only on a breaking change to an existing field.** Adding a
  feature string or a field is additive and does not bump it. A client seeing
  a `schema` higher than it knows still reads the fields it recognises rather
  than refusing the document.

#133 changed every payload that names a rider — friends, group members,
positions, circle places, presence events and the live relay's frames — to
identify them by account id. On most of those an existing field's meaning
broke outright (a `Username` or `Owner` string renamed and retyped to a
`Guid` id; a relay frame's key kept its name but not its type). Group
membership is the one exception: it already carried the handle and simply
gained the id beside it, so that shape only grew. None of it is
`/api/capabilities` — its `schema`, `features` and `idp` fields never
changed — so `schema` correctly stayed at 1: this field versions the shape
of *this one document*, not the API as a whole, and a breaking change to a
payload outside it has no version counter today. The two rules above are a
promise about this endpoint only.

It is a version-fingerprinting surface. That is accepted — the realm address
is already public, and a self-hosted open-source server's version is
discoverable regardless — and what follows from it is a content rule: this
document carries feature names and the values a client needs to configure
itself against, and nothing else. No dependency versions, no build strings,
no counts, no dependency health. §15.4 is where operational detail lives, and
it stays there.

### 15.6 Camera data

`GET /api/cameras` is unauthenticated, for the same reason `/api/capabilities` is — camera
locations are public safety information, not rider data, and gating them behind a token would
cost every self-hoster a round trip for no privacy gain (issue #303). It is covered by the
global per-IP limiter only, not the tighter anonymous policy §15.2 lists — which is why the
bbox span below is capped: an unauthenticated caller must not be able to force the whole table
to materialise and serialise in one request.

Query parameters are a bounding box: `minLat`, `minLon`, `maxLat`, `maxLon`. Each must be
within its valid range (-90/90 for latitude, -180/180 for longitude), `minLat` may not exceed
`maxLat`, `minLon` may not exceed `maxLon`, and the box may not span more than 2° on either
axis — comfortably larger than the ~0.15° span the client's own prefetch radius
(`SpeedCameras.PREFETCH_RADIUS_M` in `shared/`) ever requests. A request that fails any of
these checks is a 400.

```json
{
  "cameras": [
    {
      "id": "3e1a2b4c-....-....-....-............",
      "kind": "FixedSpeed",
      "lat": 50.85,
      "lon": 4.35,
      "polyline": null,
      "maxSpeedKmh": 50,
      "roadRef": "N9"
    }
  ]
}
```

`kind` is one of `FixedSpeed`, `MobileHotspot`, `RedLight`, `SpeedAndRedLight`, `Section` or
`AverageSpeedZone` — a client that doesn't recognise one falls back to treating it as a plain
speed camera, the "unknown reads as the safe default" rule this document uses elsewhere. A
point camera (`FixedSpeed`, `MobileHotspot`, `RedLight`, `SpeedAndRedLight`) carries
`lat`/`lon` and no `polyline`; an enforcement section (`Section`, `AverageSpeedZone`) carries a
`polyline` (an ordered list of `[lat, lon]` pairs tracing the section, at least two points) and
no `lat`/`lon`. `maxSpeedKmh` and `roadRef` are optional on either.

This endpoint is read-only: data is loaded by an operator running
`dotnet Detour.Api.dll import-cameras <path.json>` on the box that hosts the database — see
[`backend/INSTALL.md`](../backend/INSTALL.md#configuration).

### 15.7 Speed-limit data

`GET /api/speedlimits` is unauthenticated, for the same reason §15.6 is — posted speed limits
are public safety information, not rider data. It is covered by the global per-IP limiter only,
for the same reason §15.6's `/api/cameras` is, which is why its span is capped too.

Query parameters are the same bounding box: `minLat`, `minLon`, `maxLat`, `maxLon`, validated the
same way, but capped at 0.25° on either axis rather than 2° (#691): this table holds every limited
way in the region, so a 2° box was most of a country per unauthenticated request. 0.25° is still
about three times the widest span `RoadRoulette.SPEED_PREFETCH_RADIUS_M` (`shared/`) ever
requests. `/api/roads` takes the same bounding box capped at 0.6°, because spin's widest road
search (a 9.6 km radius) spans up to 0.54° of longitude at Nordkapp. A request that fails any of
these checks is a 400.

```json
{
  "ways": [
    {
      "id": "3e1a2b4c-....-....-....-............",
      "maxSpeedKmh": 70,
      "polyline": [[49.6, 6.1], [49.61, 6.11]]
    }
  ]
}
```

`polyline` is the way's own node order, at least two points — there is no point-camera-style
`lat`/`lon` shorthand here, a way is always a line.

This endpoint is read-only: data is loaded by an operator running
`dotnet Detour.Api.dll import-speedlimits <path.json>` on the box that hosts the database — see
[`backend/INSTALL.md`](../backend/INSTALL.md#configuration). Unlike `/api/cameras`, a re-import
never deletes a way this run didn't see — see `ISpeedLimitWayRepository.UpsertAsync`'s doc in
`Detour.Domain` for why a per-region import run cannot safely do that yet.

### 15.8 Municipality boundaries

`GET /api/municipality?lat=&lon=` is unauthenticated, for the same reason §15.6 is —
administrative boundary geometry is public OSM data, not rider data. Unlike §15.6/§15.7's bbox
endpoints there is no span to cap: a query here is always a single point, so no request can force
the whole table to materialise, and the endpoint is covered by the global per-IP limiter only.

```json
{
  "municipality": {
    "id": 1234,
    "name": "Esch-sur-Alzette",
    "rings": [[[49.6, 6.1], [49.61, 6.11], [49.60, 6.12]]]
  }
}
```

`municipality` is `null` when no `admin_level=8` boundary contains the point — the sea, or
outside the imported region — rather than a 404, so the client can read the answer the same way
whether or not one was found. `id` is the bare OSM relation id, not a database row id: it is what
the client persists as `Municipality.id` (`shared/`), and it has to match the id an
Overpass-sourced lookup already cached for the same relation, or a boundary already known from
before this endpoint existed would duplicate rather than merge. `rings` carries outer and inner
rings alike, each closed implicitly (the first point is not repeated as the last) — an enclave
subtracts for free under the even-odd ray cast both the backend
(`MunicipalityBoundary.Contains`) and the client (`Municipality.contains`, `shared/`) run.

This endpoint is read-only: data is loaded by an operator running
`dotnet Detour.Api.dll import-municipalities <path.json>` on the box that hosts the database —
see [`backend/INSTALL.md`](../backend/INSTALL.md#configuration). Same no-deletion-on-re-import
rule as `/api/speedlimits` and `/api/roads`, for the same reason.

### 15.9 Point-of-interest data

`GET /api/pois` is unauthenticated, for the same reason §15.6 is — POI locations are public OSM
data, not rider data. It is covered by the global per-IP limiter only, for the same reason and
with the same span cap as §15.6's `/api/cameras`.

Query parameters are the same bounding box as §15.6/§15.7 (`minLat`, `minLon`, `maxLat`,
`maxLon`, validated the same way, capped at the same 2° span), plus an optional `kind`: a
comma-separated list of `viewpoint`/`food`/`sight` — absent means every kind this table holds,
the same shape as `/api/roads`'s `classes` parameter. A request that fails a bbox check is a 400.

```json
{
  "pois": [
    {
      "id": "3e1a2b4c-....-....-....-............",
      "kind": "viewpoint",
      "name": "Belvedere",
      "lat": 49.6,
      "lon": 6.1
    }
  ]
}
```

`name` is an empty string, not absent, when the OSM element carried no `name` tag — plenty of
small cafes don't. `PoiRoulette.randomPoi` (`shared/`) falls back to a kind-specific label for
those, the same rule it already applies to an Overpass element with no name.

This endpoint is read-only: data is loaded by an operator running
`dotnet Detour.Api.dll import-pois <path.json>` on the box that hosts the database — see
[`backend/INSTALL.md`](../backend/INSTALL.md#configuration). Same no-deletion-on-re-import rule
as `/api/speedlimits`, `/api/roads` and `/api/municipality`, for the same reason.

### 15.10 Feature flags

`GET /api/flags` returns the remotely switchable rollouts (#810) for the caller: every flag the
server holds a row for, with its default, and for a signed-in caller that account's override in
place of the default where it holds one. Ordered by key.

```json
{
  "flags": [
    { "key": "flags-selftest", "enabled": true, "source": "account" }
  ]
}
```

`source` is `default` or `account`. A key matches `^[a-z0-9-]{1,64}\z` (no trailing newline). A key the server holds no
row for is not listed, and the app keeps its compiled default for it; so does a server without
this endpoint (404), which is what keeps flags free for a self-hoster on an older build.

The list is **public**: without an `Authorization` header the answer is the defaults, so every key
is readable by anyone. A key names a feature and says nothing the public repository doesn't.
Which accounts hold an override is never part of the answer.

An `Authorization` header that fails validation is a **401**, not the defaults. Answering it as
anonymous would let an expired token cache the defaults over the account's overrides; the 401
sends the app through its refresh-and-retry instead. A dashboard key (`X-Api-Key`) is not a
bearer and gets the defaults.

Covered by the global per-IP limiter only, not the anonymous policy (§15.2): that budget is sized
for guessing at sign-in, there is nothing to guess here, and the app asks on every start and
sign-in, so riders sharing one address would get a 429 and stale flags for nothing. Defaults and
overrides live in the database, not in configuration, so switching one needs no deploy.

### 15.11 Problem reports

`POST /api/problem-reports` takes a crash the app caught or a rider's "Something's wrong" note
(#811), with the app's recent event log:

```json
{
  "kind": "crash",
  "platform": "android",
  "appVersion": "3.90.0",
  "osVersion": "Android 15",
  "deviceModel": "Pixel 8",
  "occurredAt": 1761000000000,
  "note": "Froze at the roundabout",
  "stackTrace": "java.lang.IllegalStateException ...",
  "events": ["service start: boot", "trip: idle -> recording"]
}
```

`kind` is `crash` or `manual`, `platform` is `android` or `ios`, `occurredAt` is epoch
milliseconds on the device; `note`, `stackTrace` and `events` are optional. The answer is
**201** `{"id": "<uuid>"}`.

**What a report holds:** the fields above as sent, when it arrived, and the account that sent it
when the caller was signed in. The event log is the device's own (#819) and never holds
coordinates. A report also records when it was filed as a public issue and that issue's URL, which the
loop host sets (below).

**Who sends it:** anyone, signed in or not, because the rider who most needs to report a problem
may be the one who cannot sign in. A valid bearer links the report to the account. An
`Authorization` header that fails validation is a **401**, not an anonymous report, so the app
refreshes and retries rather than filing a signed-in rider's report under nobody. Every caller
is held to the anonymous rate-limit policy (§15.2).

**Who reads it:** administrators only (§13), and the loop host is the one that does. Nothing is
sent anywhere from this server: the loop host's public issue is a redacted copy it makes itself.

`GET /api/admin/problem-reports` answers `{"reports": [...]}`, oldest first by arrival (then
id). Each report has `id`, `receivedAt`, `kind`, `platform`, `appVersion`, `osVersion`,
`deviceModel`, `occurredAt`, `note`, `stackTrace`, `events`, `reporter`, `filedAt` and
`filedIssue`, times in epoch milliseconds. `filed=false` (or `true`) filters on whether it was
filed; left out, it lists both. `limit` defaults to 50 and is held to 200. `after` is the last id
of the previous page; an id that no longer exists is a **400**, and the caller starts again from
the first page. The list runs the same retention prune as an insert before it reads.

`reporter` is `HMAC-SHA256(user id)` under a server key, hex-encoded, and `null` for an
anonymous report. One account always gives the same value and two never share one, so the loop
host can count distinct riders behind a crash; it cannot turn the value back into an account.
The key is `ProblemReports:ReporterKeySecret`, or, when that is blank, one the server makes on
first use and keeps in its database, so a restart does not change it. The response carries no
user id or username; the loop host redacts usernames from a note by reading the account list.

`POST /api/admin/problem-reports/{id}/filed` with `{"issue": "<url>"}` (an https URL, at most
512 characters) sets when it was filed and the issue, and answers **204**. Calling it again is a
no-op that keeps the first issue. An unknown id is a **404**.

**How long it stays:** `ProblemReports:RetentionDays` (default 30) after it arrived, and at most
the newest `ProblemReports:MaxRows` (default 5 000) in all. Both are enforced as each report
arrives, like every other retention cap (§14), so an old report is gone by the next one rather
than at a fixed time. A rider's reports go with their account (§13); an anonymous one leaves by
retention alone.

**Caps:** a field past its cap is a **400** (note ≤ 2 000 characters, stack trace ≤ 64 KB,
event log ≤ 256 KB in total, app version, OS version and device model ≤ 128 characters each). A
body past 512 KB is a **413**.

## 16. Limits and defaults

| Setting | Default |
|---|---|
| Access token lifetime | 15 minutes (realm) |
| Session idle / max | 90 days (realm) |
| Handle | 3–24 characters, `^[A-Za-z0-9_.-]{3,24}$` |
| Email | ≤ 254 characters |
| Request body | 64 MB, compressed and decompressed |
| Group name | 1–40 characters |
| Circle members | 15 |
| Badges per account | 200 |
| Badge id | ≤ 40 characters, `^[a-z]+_[0-9]+$` |
| Shared route payload | 512 KB |
| Shared routes per (recipient, sender) | 50 |
| Route inbox page | 100 newest |
| Route stops | ≥ 2 |
| Planned ride title | 1–80 characters |
| Planned ride meeting-point label | ≤ 60 characters |
| Planned ride description | ≤ 2 000 characters |
| Circle place payload | 64 KB |
| Circle place radius | > 0 m and ≤ 50 000 m |
| Circle places per (circle, owner) | 50 |
| Presence events per circle | 500 newest |
| Problem report body | 512 KB |
| Problem report note | ≤ 2 000 characters |
| Problem report stack trace / event log | 64 KB / 256 KB |
| Problem reports kept | 30 days, 5 000 newest (configurable) |
| Voice frame | ≤ 4 KiB binary, 1–6 Opus packets |
| Destination candidates per offer | 1–3 |
| Destination name | ≤ 80 characters |
| Dashboard: rides per request | ≤ 500 |
| Dashboard: trace thinning | 1 in 1 … 1 in 50 |
| Cache duration | 120 s, fail-safe 600 s |

Every cap in the second half of that table lives in `DetourLimits` — one file,
because each exists so that one client cannot grow another's data without bound.
Changing one is a product decision, and the entity that enforces it, the column
sized for it and the test that pins it all read from there.

## 17. What changed when identity moved to Keycloak

Recorded because the app, the docs and half the deployment advice predate it.

1. **Passwords, sessions, resets, invites and admin sessions are gone from this
   service.** The rules they encoded did not disappear — fail-closed
   registration, uniform answers, a single live reset link, a reset that revokes
   everything — they are realm configuration now, and
   [REALM.md](../docker/dev/config/keycloak/REALM.md) is where each one is
   accounted for.
2. **Dashboard API keys stayed**, because nothing in the realm issues a
   read-only, owner-scoped credential for a home dashboard.
3. **Administration shrank to metadata and deletion** ([§13](#13-administration)).
4. **The live relay became an ordinary endpoint** under `/api/live` instead of a
   second listener on its own port — which removed the separate hostname and
   access rule it used to need.
5. **Fog sharing, group membership and friendship stayed here.** They are
   authorisation decisions but they are domain state, not identity, and they
   belong in the application regardless of who issues tokens.
6. **One large opaque blob per trip, route and place** survived the port
   deliberately: the service cannot read what it does not parse.
7. **Trips and track points are still joined by instant, not by identifier**,
   because a trace line carries no trip reference.
8. **Deletion is still user-driven** and propagates through the sync merge.
   There is no server-side retention policy on trips or traces.
9. **There is no importer for the old `detour.db`**, and passwords cannot be
   carried across at all — the realm never saw the old hashes.

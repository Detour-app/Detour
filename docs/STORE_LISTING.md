# Play Store listing — Detour

Copy for the Play Console fields, plus the answers the App content section
needs. Character limits are Play's; counts below are current.

## App name (max 30)

```
Detour: random drive roulette
```

29 characters. Plain `Detour` also works but gives search nothing to match on.

## Short description (max 80)

```
Don't know where to drive? Spin for a random destination, then track the ride.
```

78 characters.

## Full description (max 4000)

```
Some days the only thing stopping a ride is not knowing where to go. Detour
picks for you.

Set a radius, pick a direction if you care about one, and hit the dice. Detour
drops a random point on a real road inside that radius, offers three routed
candidates, and sends you off. Then it records what you actually rode.

SPIN A DESTINATION
• A random point on a genuine road, not an empty field in the middle of nowhere
• Moto and car modes, each with its own radius range and its own idea of
  which roads count
• Three candidates per spin, with routed distance and ETA
• Navigate in the app, or hand the destination to Google Maps, Waze or whatever
  else you have installed

RECORD THE RIDE
• Trips start on their own when you settle into a driving pace, and end
  themselves when you are done — a traffic light does not cut a ride short
• Distance, duration, average and top speed, and on a moto the peak lean angle
  and cornering g
• Assign paired Bluetooth devices to a vehicle — intercom to the moto,
  infotainment to the car — and every trip files itself under the right one
• Full history grouped by month, with the shape of each route drawn on the row

FOG OF WAR
Everywhere you have ridden is permanently uncovered on the map. Everywhere else
sits under a scrim, waiting. The reveal corridor is yours to set, and the whole
overlay switches off when you just want to read the map.

BADGES AND COVERAGE
Distance, top speed, single ride, places and coverage. Coverage is measured
honestly: the share of a municipality's actual road network you have driven,
resolved from OpenStreetMap boundaries.

IN THE CAR
An Android Auto screen for spinning and driving a ride on the head unit.

YOURS, NOT OURS
Detour needs no account. Trips, traces and fog live in private storage on your
phone. Routes come from a routing server that covers the Benelux, or from your own. There is no advertising, no analytics and no crash
reporting of any kind — none, not "anonymised".

Routing and address search can point at instances you run yourself, and if you
run the Detour server too, your trips, fog of war and friends sync to hardware
you own.

Map data © OpenStreetMap contributors, ODbL. Tiles by OpenFreeMap. Geocoding by
Photon.
```

### Decide this before submitting

The Play build bakes in one server address: `https://detour.jellemax.be`, for
routing only (`PLAY_ROUTING_URL` in `build.yml`), because Google's Android Auto
review rejected a fresh install that could not navigate. It bakes in no sync
server or realm, and the realm's issuer has no runtime setting — so on a Play install, signing in is
unavailable and every account feature behaves as it does when signed out. The
copy above therefore describes sync as something you get by running the server
*and* building the app, which is honest but easy to misread as "sign in from the
store build".

Two ways to resolve it, and it is a product decision rather than a wording one:
bake a default realm into the release build, or trim the sync sentence to
routing and search only. Until one is picked, the paragraph stays as written and
[App access](#app-content-answers) below says the same thing to the reviewer.

## Graphics needed

| Asset | Spec | Source |
|---|---|---|
| App icon | 512×512 PNG, 32-bit | `docs/play/icon-512.png` |
| Feature graphic | 1024×500 PNG, no alpha | `docs/play/feature-graphic.png` |
| Phone screenshots | 2–8, min 1080px on the short side | `docs/screenshots/` — map, spin, route, fog, history |

The first two are generated from the launcher icon's own geometry by
`python3 tools/icon/gen_play_assets.py`, so they follow any change made in
`tools/icon/gen_icon.py` instead of drifting from what installs on the phone.

The README screenshots were taken on a throwaway profile with a mocked GPS
position, so they are safe to publish as-is.

## App content answers

- **Privacy policy URL** — `https://detour-app.github.io/Detour/privacy.html`
  (enable GitHub Pages first: repo Settings → Pages → source `main` / `/docs`)
- **App access** — all functionality is available without restrictions. Sign-in
  is optional, reaches only a server the user supplies, and is unavailable in
  this build because it carries no sync server, so no test credentials
  are required or possible. Say so in the free-text box, with the
  [Android Auto steps](ANDROID_AUTO.md#steps-for-a-play-reviewer).
- **Ads** — no ads.
- **Content rating** — Utility/Productivity/Communication questionnaire; answer
  no to every content category. User-to-user communication: **yes** — friends,
  convoys and circles let users see and message each other's presence, and the
  answer should not change if push-to-talk returns.
- **Target audience** — 18+ (it is a driving app), not appealing to children.
- **News app** — no.
- **Data safety** — see below.
- **Government apps** — no.
- **Financial features** — none.

## Data safety form

The Play build sends start and destination coordinates to the developer's routing
server whenever the user asks for a route or a road spin
([privacy policy](privacy.html#routing)). At app start it also asks that server which
routing options it supports (`/info`), with no location or identifier. There is no default sync server; any
sync target is one the user configures. The only identifiers it sends off the device on
its own, unasked, are Firebase Cloud Messaging's
installation ID and push token, to Google, at app start
([privacy policy](privacy.html#push), [PUSH.md](PUSH.md)). Play counts data an
SDK sends as collected by the app, so the answer is **yes**, with this table:

| Data type | Collected | Shared | Purpose | Optional |
|---|---|---|---|---|
| Device or other IDs | Yes | No | App functionality (push wake-ups for circle alerts) | No — FCM initialises at app start whether or not the rider signs in |
| Location (precise) | Yes | No | App functionality (routes from the default routing server; sync, if the user configures it) | Yes, only when the user asks for a route, and their own server replaces the default |
| Personal info (name/email) | Yes | No | Account management | Yes, sign-in is optional |
| Audio | No | No | — | Push-to-talk is not carried today; when it returns it is transient and never stored |

- **Device or other IDs → Shared: No.** Google receives the IDs as FCM, the
  service provider delivering the app's own push messages, which Play does not
  count as sharing. The IDs are not ephemeral: FCM keeps them for the life of
  the install.
- **Location** is collected: the default routing server is the developer's. Do
  not answer "processed ephemerally" unless the server's logs are known to drop
  the coordinates.
- **Personal info** is only defensible as "not collected" because the developer
  operates no endpoint that receives it from this build; declaring it, as
  above, over-discloses rather than argues the point later.
- **If FCM auto-init is ever gated on sign-in** (`firebase_messaging_auto_init_enabled=false`
  in the manifest, enabled in `Push.refresh`), the Device or other IDs row
  becomes *Optional: Yes*.

- **Data encrypted in transit** — yes (HTTPS/WSS throughout).
- **Users can request data deletion** — yes; uninstall wipes local data, and
  You → Profile & account → Delete account calls `DELETE /api/me`, which removes
  every row the account owns on its server (#700).
- **Delete account URL** (Data safety → Data deletion) —
  `https://detour-app.github.io/Detour/delete-account.html`: the in-app steps, and
  for a rider who has uninstalled, the server's Keycloak account console plus
  asking that server's administrator.


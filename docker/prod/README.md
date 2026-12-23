# Running Detour somewhere real

**Running it for a group of friends?** [GROUP.md](GROUP.md) is the short
version: one server, `./detour setup`, and invites.

The whole stack from published images, rather than a development machine with an
IDE attached. For what each configuration key means, see
[`backend/INSTALL.md`](../../backend/INSTALL.md); this covers standing it up.

> **Breaking change: Postgres 19.** Once the compose files here say
> `postgres:19-alpine`, `docker compose pull && docker compose up -d` is not
> enough: 19 refuses to start on an existing 18 or 17 volume, taking the API and
> sign-in down. Dump both databases **before** you update the files:
> [Postgres 19](#postgres-19-dump-and-restore).

> **Breaking change (2026-09).** Keycloak is no longer in `docker-compose.yml`.
> It moved to the `docker-compose.idp.yml` layer, and `keycloak-db` is now
> Postgres 18 (was 17). If you were running
> `docker compose -f docker/prod/docker-compose.yml up -d`, that now starts the
> API and its database **only** — every authenticated request 401s until an
> issuer is reachable. Set `COMPOSE_FILE` in `.env` (below) and a fresh copy is
> correct. Upgrading an existing install: dump `keycloak-db` first — the
> [dump and restore](#postgres-19-dump-and-restore) steps work from 17 too.

## Before you start

Be honest about the shape first: this is **five processes minimum** — the API,
its Postgres, Keycloak, Keycloak's Postgres, and a reverse proxy — plus routing
(GraphHopper) and search (Photon), which `docker/prod/` now ships as opt-in
layers rather than leaving to you. Accounts, passwords and resets stop being this
project's job, which is the point, but it is not a smaller thing to run than the
single-file Python server it replaced. There is no importer for an old
`detour.db`, and passwords cannot be carried across at all.

**A development machine** — working passwords on purpose, Keycloak in dev mode,
the realm imported, and GraphHopper included. From the repo root:

```bash
docker compose -f docker/dev/docker-compose.yml up -d
```

**Anywhere real** — no default passwords anywhere; compose refuses to start until
every secret is set, and the realm it imports ships no users (the dev realm ships
one whose password is in this repository). `.env` carries a `COMPOSE_FILE` line that
picks which layers run (API only, `+idp`, `+routing`, `+search`); every command
after that needs no `-f` flags:

```bash
cp docker/prod/.env.example docker/prod/.env
docker compose up -d          # from docker/prod/
```

The rest of what you may need:

| Document | Covers |
| --- | --- |
| [backend/INSTALL.md](../../backend/INSTALL.md) | Every configuration key, the container, the reverse-proxy trap, what is still missing |
| [docker/proxmox/README.md](../proxmox/README.md) | One command on a Proxmox VE host: an LXC with Docker and this kit set up and running |
| [CLOUDFLARE.md](CLOUDFLARE.md) | Exposing it through a tunnel — and why nothing may sit behind Access |
| [docker/dev/README.md](../../docker/dev/README.md) | The local stack: canonical ports, the realm, dev credentials |
| [docker/dev/config/keycloak/REALM.md](../../docker/dev/config/keycloak/REALM.md) | Why the realm is configured the way it is |
| [backend/README.md](../../backend/README.md) | The service itself: layout, conventions, what is deliberately absent |
| [bruno/README.md](../../bruno/README.md) | Poking at every endpoint by hand |

How the services fit together, and what breaks without each, is
[docs/ARCHITECTURE.md](../../docs/ARCHITECTURE.md).

## Quick start

```bash
cp .env.example .env
# Fill every blank secret — compose refuses to start otherwise. Pick a
# COMPOSE_FILE line near the top of .env (the default is the full stack).
docker compose up -d
```

`COMPOSE_FILE` in `.env` lists the layer files to apply. `docker compose` reads
it, so every command from this directory needs no `-f` flags — `up`, `pull`,
`logs`, `down` all just work. Run compose from `docker/prod/`: the paths in
`COMPOSE_FILE` are relative to it.

To add or drop a layer later, edit that one line and `docker compose up -d`
again.

## The layers

| Add to `COMPOSE_FILE` | Brings up | You want it when |
| --- | --- | --- |
| `docker-compose.yml` | `api`, `db` | always — this is the base |
| `:docker-compose.idp.yml` | `keycloak`, `keycloak-db` | you are not running your own identity provider. Without it, nobody can sign in |
| `:docker-compose.routing.yml` | `osm-extract` and `osm-maxspeed` (one-shot), `graphhopper` | you want in-app turn-by-turn and routed spin distances/ETAs. Without it, "Navigate in app" is absent and spins fall back to crow-flies |
| `:docker-compose.search.yml` | `photon` | you want address search on your own hardware. Without it, the app uses the public `photon.komoot.io` (Settings can forbid that) |
| `:docker-compose.cloudflare.yml` | `cloudflared` | you expose the stack through a Cloudflare tunnel — see [CLOUDFLARE.md](CLOUDFLARE.md) |
| `:docker-compose.proxy.yml` | `proxy` (nginx) | you want one public hostname path-routed to API + GraphHopper + Photon instead of one address per service. Without `+routing` or `+search` in the list, nginx still boots and only `/route` or `/api/` answers 502. With `+routing`, needs `ROUTING_BASE_URL` set to that hostname as a full `https://` URL (`https://detour.example`, not `detour.example` or `http://`: the app refuses those without telling anyone), or riders get no in-app navigation (see below) |
| `:docker-compose.caddy.yml` | `caddy` | you want TLS on one public hostname with an automatic Let's Encrypt certificate: Keycloak under `/auth` (`/auth/admin` is 403, use an SSH tunnel), everything else through `proxy`. Needs `+idp` and `+proxy` before it, ports 80/443 open, and Docker Compose 2.24.4+. Binds `proxy` to loopback. Not with `cloudflare` — see the [file header](docker-compose.caddy.yml) and `.env.example` |

The order is the colon-separated list in `.env`, e.g.

```properties
COMPOSE_FILE=docker-compose.yml:docker-compose.idp.yml:docker-compose.routing.yml:docker-compose.search.yml
```

`cloudflare` / `proxy` / `caddy` go on the end of whatever list you chose
(`caddy` after `proxy`).

**Breaking since app 4.9.0 (#854): announce routing or riders lose it.** The app
used to send route requests to the server address a rider typed whenever the
server announced no routing. It no longer does: once `/api/capabilities` answers,
the app routes only through the `routing.baseUrl` it announces (or an address the
rider typed under Routing). Any deployment that serves `/route` on the API's own
address without announcing it (the `proxy` layer, `caddy` in front of it, your
own reverse proxy, Cloudflare path rules) must set `ROUTING_BASE_URL` in `.env`
to a full `https://` URL, or its riders lose "Navigate in app" and routed spins once they update. A routing
address announced on another host waits for the rider to accept it in Settings;
declined, it means no in-app navigation either.

## First boot

The base and `+idp` layers come up in under a minute. `+routing` and `+search`
do not, and that is expected, not a failure:

- **GraphHopper** downloads the OSM extract for your region, then builds the
  routing graph and the contraction hierarchies for both profiles. That is
  **25 min (`benelux`) to 65 min (`germany`)** and wants `GRAPHHOPPER_HEAP` of
  RAM on the machine doing it. `/health` reports down for the whole build and the
  container sits at `health: starting` — `start_period` is sized to outlast it.
  `docker compose logs -f graphhopper` shows progress. The result lands in the
  `graphhopper-data` volume, so later starts are seconds; deleting that volume,
  or changing `OSM_REGION` or the profile set, pays for the build again. It does
  not follow later OSM edits on its own: see "Keeping the routing graph current".
- **Photon** downloads `PHOTON_REGION`'s prebuilt country index (a few hundred MB
  and up), extracts it, then serves. Until it finishes, `/status` is down and
  every query returns zero results rather than an error.
  `docker compose logs -f photon`.

Nothing `depends_on` GraphHopper or Photon with a hard condition, so the rest of
the stack is usable while they build.

## Regions

`OSM_REGION` picks a curated extract; `OSM_EXTRACT_URL` overrides it with any
Geofabrik `.pbf` path for a region we do not curate (you own the RAM budget
then). The curated three, first-boot cost on GraphHopper 11 (graph + CH for
`car` and `moto`):

| `OSM_REGION` | Heap | Build |
| --- | --- | --- |
| `benelux` | ~10 GB | ~25 min |
| `france` | ~18 GB | ~50 min |
| `germany` | ~22 GB | ~65 min |

*Figures are estimates from the extract sizes, not yet measured against a real
build — watch `docker compose logs -f graphhopper` for your actual numbers.*

`benelux` runs on a modest box. `france` and `germany` need a build machine with
real RAM until sub-project 2's prebuilt graphs land (they drop the serve need to
~4 GB). The list lives in
[`config/regions.env`](config/regions.env), mounted into the init container — a
new region is a one-line PR, no image rebuild.

## What you get

| Service | Published on | Layer | Notes |
| --- | --- | --- | --- |
| `api` | `127.0.0.1:7500` | base | The image from GHCR, applying its own migrations at startup |
| `db` | internal only | base | The API's Postgres |
| `keycloak` | `127.0.0.1:7580` | `+idp` | Owns every account and password |
| `keycloak-db` | internal only | `+idp` | Separate instance on purpose |
| `graphhopper` | `127.0.0.1:7510` | `+routing` | GraphHopper 11, profiles `car` and `moto` |
| `photon` | `127.0.0.1:2322` | `+search` | One country per `PHOTON_REGION` |
| `redis` | internal only | base | Off unless `--profile cache` |
| `caddy` | `0.0.0.0:80`, `0.0.0.0:443` | `+caddy` | The only public ports; TLS for `DETOUR_HOSTNAME` |

Published ports bind to loopback (`caddy` excepted, it is the TLS front). Put a reverse proxy with TLS in front — Keycloak
issues tokens against one fixed issuer URL, and that URL wants to be `https`,
permanently, because changing it invalidates every token and every stored
redirect URI. The app talks to GraphHopper and Photon directly, so those need to
be reachable too — the `proxy` / `cloudflare` layers do that.

## The realm

With `+idp`, Keycloak imports `config/keycloak/prod-realm.json` on its first start
and creates the `detour` realm from it. There is nothing to click through. The
realm has:

- realm roles `detour-user` (every new account gets it) and `detour-admin`. Only
  `detour-admin` gates anything, the administration endpoints.
- `detour-api`, the audience the API validates. It has no flows and is never
  signed into.
- `detour-app`, the phone's client. Public with PKCE `S256`, no direct access
  grants, redirect `detour://auth/callback`.
- `detour-web`, the web planner's client at `https://<DETOUR_HOSTNAME>/planner`.
  Public with PKCE `S256`, no refresh tokens. Keycloak fills its redirect from
  `DETOUR_HOSTNAME` in `.env` when it imports the file.
- the username rule the backend enforces: 3–24 letters, digits, dots, dashes or
  underscores.
- the group realm's security settings, not Keycloak's defaults: 90-day sessions,
  so the app doesn't sign riders out after 30 minutes idle; brute-force lockout;
  a password policy; and riders may rename themselves. The reasons are in
  [REALM.md](../../docker/dev/config/keycloak/REALM.md).
- no users, and self-registration off. Create accounts in the admin console, or use
  `./detour invite` on a kit install.

It is not `docker/dev`'s realm. That one ships a user with a published password
and a client that accepts any `localhost` redirect.

Keycloak skips the import when a `detour` realm already exists, so a restart, an
upgrade or an edit to the file changes nothing on a running server. Change a live
realm in the admin console. With `+group`, `group-realm.json` is imported instead.

The sign-in page uses the `detour` login theme from `config/keycloak/themes/`,
which the `+idp` layer mounts into Keycloak. **A realm that already existed** keeps
Keycloak's own page. To switch it, update the files, recreate Keycloak, then in the
admin console pick realm `detour` → Realm settings → Themes → Login theme →
`detour` → Save. Or run this from `docker/prod/`:

```bash
docker compose up -d keycloak
docker compose exec keycloak sh -c '/opt/keycloak/bin/kcadm.sh update realms/detour -s loginTheme=detour \
  --no-config --server "http://localhost:8080${KC_HTTP_RELATIVE_PATH%/}" --realm master \
  --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD"'
```

Keycloak keeps compressed copies of theme files in its data volume. If an update
changes the theme and the page looks as before, clear them:

```bash
docker compose exec keycloak rm -rf /opt/keycloak/data/tmp/kc-gzip-cache
docker compose restart keycloak
```

**A server set up before the planner** has a realm without `detour-web`. Set
`DETOUR_HOSTNAME` in `.env`, then run this once from `docker/prod/`:

```bash
./detour add-planner
```

It adds the client, or points an existing one at `DETOUR_HOSTNAME` again, and
touches nothing else. It signs in with `KC_ADMIN_*`. If Keycloak refuses them, for
example because the bootstrap admin was deleted, it makes a temporary
administrator with Keycloak's `bootstrap-admin` command in a second container,
uses it, and deletes it. That takes about a minute and does not stop Keycloak.

**Your own identity provider** (no `+idp`): create the same roles and clients
there by hand. `prod-realm.json` is the shape to copy.

Keep `KC_ADMIN_*` in `.env`, and keep the bootstrap admin *user* in the `master`
realm, even when Keycloak's console suggests deleting it. Compose won't start
without the variables, and `./detour` signs in as that user.

Known gaps:

- A blank `DETOUR_HOSTNAME` (no `+caddy`, no kit) imports `detour-web` with an
  unusable redirect. Set it, then run `./detour add-planner`.
- A server whose realm has another name (with `IDP_ISSUER` to match) gets an unused
  `detour` realm imported next to it. It holds no users. Delete it in the admin
  console if it bothers you.

## Upgrading

```bash
docker compose pull
docker compose up -d
```

`docker compose` reads `COMPOSE_FILE` from `.env`, so this pulls and recreates
exactly the layers you run.

With the `routing` layer, a release that changes `config/graphhopper/` (this one
does, #1209) needs the graph rebuilt before `graphhopper` is recreated, or it
refuses to load the old graph and routing stays down: run
`./scripts/rebuild-graph.sh` first. See
[Rebuilding after a config change](#rebuilding-after-a-config-change).

If the new compose files move `db` or `keycloak-db` to a newer Postgres major,
do [Postgres 19: dump and restore](#postgres-19-dump-and-restore) instead.

`DETOUR_IMAGE_TAG=latest` follows `main`. Pin it to a commit sha for a deployment
you can roll back to a known build — `latest` cannot be rolled back to, because it
has already moved.

With `+idp`, an existing realm keeps Keycloak's stock sign-in page after the
update; [The realm](#the-realm) has the one command that switches it to Detour's.

The API applies migrations on startup, so a `pull` that crosses a schema change
applies it the moment the container comes up. Back up `postgres-data` first.

This release adds a third stateful volume, `api-dataprotection`, mounted on the
API at `/keys` (see [Backups](#backups)). Update the compose file and the image
together. A `DETOUR_IMAGE_TAG` pinned to an older build does no harm: that API
never writes to `/keys`, so the volume stays empty, and the first newer image
to mount it hands it to the API's user. If `PUT /api/me/here-key` answers 500
with a permission error in `docker compose logs api` anyway, the volume is not
writable by that user. Give it back and restart:

```bash
docker compose run --rm --no-deps --user root --entrypoint chown api -R 1654 /keys
docker compose restart api
```

### Postgres 19: dump and restore

Needed once, by every existing install, when `db` and `keycloak-db` move to
`postgres:19-alpine`. Postgres does not upgrade its data directory across a
major version in place. The same steps work from 18 and from 17. A fresh
install needs none of this.

Run everything from `docker/prod`. Without the `+idp` layer, leave out
`keycloak`, `keycloak-db` and their volume.

**1. Dump, with your old compose files still in place.** Stop the writers first,
so nothing changes after the dump:

```bash
docker compose stop api keycloak
umask 077   # the dumps hold accounts and every trip
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB"' > detour-db.sql
docker compose exec -T keycloak-db sh -c 'pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB"' > keycloak-db.sql
tail -n 5 detour-db.sql keycloak-db.sql
```

Both files must show `PostgreSQL database dump complete` in those last lines. If one does not,
stop here. Copy both somewhere off the server.

**2. Remove the two database volumes.** This deletes the old databases; the
dumps are now your only copy. Never use `docker compose down -v`, which deletes
every other volume too.

```bash
docker compose rm -sf db keycloak-db
docker volume ls   # confirm the names: <PROJECT_NAME>_postgres-data and so on
docker volume rm detour_postgres-data detour_keycloak-db-data
```

**3. Update the compose files** (`git pull`, or however you installed them),
then start the databases alone and restore into them:

```bash
docker compose pull
docker compose up -d db keycloak-db
# -h: wait for the real server, not the temporary one that initialises the volume
until docker compose exec -T db sh -c 'pg_isready -h localhost -U "$POSTGRES_USER"'; do sleep 2; done
until docker compose exec -T keycloak-db sh -c 'pg_isready -h localhost -U "$POSTGRES_USER"'; do sleep 2; done
docker compose exec -T db sh -c 'psql -q -v ON_ERROR_STOP=1 --single-transaction -U "$POSTGRES_USER" "$POSTGRES_DB"' < detour-db.sql
docker compose exec -T keycloak-db sh -c 'psql -q -v ON_ERROR_STOP=1 --single-transaction -U "$POSTGRES_USER" "$POSTGRES_DB"' < keycloak-db.sql
```

Do not start the API or Keycloak before the restore: they would create their
tables in the empty database, and the restore would then fail.

**4. Start the rest** and check that you can sign in and see your trips:

```bash
docker compose up -d
```

**Already ran `up -d` on 19?** The databases refuse to start and nothing is
lost. Set the `image:` of `db` and `keycloak-db` back to the version you had
(`postgres:18-alpine`; an older `keycloak-db` may be on 17, with its volume
mounted at `/var/lib/postgresql/data`), start them, and begin at step 1. Undo
that edit before step 3, or `git pull` refuses to update the file.

### Keeping the routing graph current

GraphHopper reads the OSM extract only when it builds the graph. After that it
loads `graphhopper-data` and never looks at OSM again, so the router stays on the
map of the day it was built. The basemap (OpenFreeMap) refreshes weekly: a street
made one-way since your first boot shows the new arrows on the map while the
route line still runs the old way down it (#1077). Restarting does not help, and
since #1077 a restart does not download a new extract either (before, it fetched
the whole file again whenever Geofabrik had published a newer one, about daily,
and nothing imported it).

`scripts/rebuild-graph.sh` downloads the current extract, builds a new graph next
to the one being served, and swaps it in:

```bash
./scripts/rebuild-graph.sh               # routing stays up during the build
./scripts/rebuild-graph.sh --stop-first  # stop GraphHopper first, to free its RAM
```

The build takes the time in the Regions table above (~25 min for `benelux`).
Routing is down only for the swap: the time GraphHopper takes to load a graph,
seconds to a few minutes. If the new graph does not come up within
`REBUILD_LOAD_TIMEOUT` (900 s), the script puts the previous one back and exits
non-zero. A failed download or build leaves the served graph as it was. The last
line it prints is the new graph's `data_date`, the OSM timestamp your routes now
reflect; `curl localhost:7510/info` shows it any time.

The `osm-maxspeed` service writes a second copy of the extract on `osm-data`
(`region.resolved.osm.pbf`), so the extract takes about twice the space there.

What it needs beyond the stack's own:

- **Disk** for a second graph on the `graphhopper-data` volume while it builds
  (about the size of the current one; `docker system df -v`).
- **RAM** for a second JVM: the build gets `GRAPHHOPPER_HEAP` while the running
  server keeps its own. On a box that can hold only one, use `--stop-first`:
  routing is then down for the whole build, as on first boot.

**Run it monthly**, from cron on the host, at an hour nobody rides. Weekly
matches the basemap if the box has the RAM to spare; Geofabrik publishes daily,
so more often buys nothing worth a build.

```cron
# m h dom mon dow
0 4 1 * * cd /opt/detour/docker/prod && ./scripts/rebuild-graph.sh >> /var/log/detour-graph.log 2>&1
```

### Rebuilding after a config change

The graph is now built from `region.resolved.osm.pbf`, a copy of the extract in
which Belgian roads tagged only `maxspeed:type` have their limit filled in
(#1211). A graph built earlier keeps loading and lacks those limits, so run
`./scripts/rebuild-graph.sh` after pulling to get them. For the speed sign when
not navigating, which comes from `/api/speedlimits`, run
`tools/speedlimit-importer` on that file too.

`config/graphhopper/closures.json` and the `car_temporal_access` encoded value
(#1210) make both profiles avoid roads closed by a `*:conditional=no` tag. They
change the graph too, so run `./scripts/rebuild-graph.sh` after pulling, as
below. GraphHopper reads the date once, at import: a closure that only applies
part of the year follows the last rebuild, so schedule one (above).

`config/graphhopper/destination.json` (#1209) changed both profiles. A graph
built before it does not match the new config, so after pulling run
`./scripts/rebuild-graph.sh` straight away: until the new graph is in,
recreating the `graphhopper` container leaves it unable to load the old one.

`graph.encoded_values` in `config/graphhopper/config.yml` has grown twice:
`toll` (#586), so the app's avoid-tolls, -unpaved and -ferries rules have
something to read, and `curvature` (#650), for the curvy A→B presets below. A
graph built before either is missing it. GraphHopper fixes its encoded values when
it builds the graph, so an existing `graphhopper-data` volume does not gain one
by restarting (and GraphHopper may refuse to load a graph whose values differ
from the config). Pull the new config and run `./scripts/rebuild-graph.sh`: the
build reads the current `config.yml` and `.env`, so the graph it swaps in has the
new values, and the extract is refreshed on the way.

Dropping the volume still works and needs no second graph's worth of disk or
RAM, but routing is down for the whole build:

```bash
# rm, not stop: a stopped container still holds the volume and `volume rm` refuses.
docker compose rm --stop --force graphhopper
# <project>_graphhopper-data — confirm the exact name with `docker volume ls`.
docker volume rm detour_graphhopper-data
docker compose up -d graphhopper
```

While GraphHopper is still serving a graph without `toll` or `curvature`,
routing works as before. The app can read GraphHopper's `/info` for the values
the graph has, and the avoid toggles (#587) and curvy presets treat a missing one
as unsupported rather than sending a rule that would fail. With the `proxy`
layer, `/info` is forwarded from this release on; behind an older
`detour.conf.template` it 404s and the app reads that as unsupported too.

### Elevation

Off by default. With it on, the web planner (`/planner`) draws an elevation
profile and the total climb under the map for the route it has open (#916).
Nothing else changes: saved routes stay 2-D and the app never asks for heights.

Set a provider in `.env` and rebuild the graph as in "Rebuilding after a config
change" above, in the same step: edit the variable, then run
`./scripts/rebuild-graph.sh` (the running server keeps its old setting until the
swap recreates it), or drop `graphhopper-data`. GraphHopper refuses to load a graph built the other way, so
a plain `docker compose up -d` after the edit leaves it crash-looping on
`Configured dimension elevation=true is not equal to dimension of loaded graph`
and routing down until the rebuild. Turning it off without a rebuild fails the
same way, with the values swapped.

```bash
GRAPHHOPPER_ELEVATION=srtm   # or cgiar; blank = off
```

The build then downloads the region's elevation tiles (SRTM 1°×1° tiles from
`srtm.kurviger.de`, GraphHopper's default mirror) into `elevation-cache/` on the
`graphhopper-data` volume. `scripts/rebuild-graph.sh` keeps that directory for
the next build; dropping the volume downloads them again. Measured on GraphHopper 11 for `luxembourg` (4 tiles, 5 MB):
about 30 s either way, so the tiles cost less than the build itself. `benelux`
spans up to ~30 tiles (fewer: SRTM has none over the sea); its build with
elevation has not been timed yet, so expect the ~25 min above plus their
download. Routing is down for the whole rebuild. Turning it off again is the same
rebuild with the variable blank.

### Curvy routing presets

The app's curvy A→B slider (#635) has three stops — fast, balanced, twisty —
and each is a set of GraphHopper custom-model priority rules on the `moto`
profile, in [`config/graphhopper/presets/`](config/graphhopper/presets/):

| Preset | Rules (`multiply_by`, all ≤ 1) |
| --- | --- |
| [`fast.json`](config/graphhopper/presets/fast.json) | none — the plain `moto` route |
| [`balanced.json`](config/graphhopper/presets/balanced.json) | motorway/trunk ×0.5, straight (`curvature >= 0.98`) ×0.7 |
| [`twisty.json`](config/graphhopper/presets/twisty.json) | motorway/trunk ×0.1, straight ×0.4, nearly straight (`0.9 <= curvature < 0.98`) ×0.7 |

Twisty's motorway and straight numbers are GraphHopper 11's own
`motorcycle.json` and `curvature.json`; the rest are untuned starting points.

They are **request-time** rules, not server profiles: nothing mounts these files
into the container, and adding one changes no route by itself. The app sends
the preset with every curvy request, as `POST /route` with `profile: moto`,
`"ch.disable": true` and the file's contents as `custom_model` (merged after any
avoid rules). GraphHopper applies them on top of `car.json` +
`destination.json` + `closures.json` + `moto.json`, and the files are what the app's
`CurvyPreset` sends — keep the two in step. Fast is the normal `GET /route`,
so it still uses the contraction hierarchy. To try one by hand:

```bash
jq -n --slurpfile m config/graphhopper/presets/twisty.json \
  '{profile: "moto", "ch.disable": true, points: [[4.70, 50.88], [5.57, 50.63]],
    custom_model: $m[0]}' \
  | curl -s -X POST -H 'Content-Type: application/json' -d @- \
      http://127.0.0.1:7510/route | jq '.paths[0] | {distance, time}'
```

What the server needs: `curvature` in `graph.encoded_values` (a rebuild, see
above), plus `road_class`, which was already there. `curvature` is GraphHopper's
beeline-over-road-length per edge, stored in 0.05 steps from 0.25 to 1.0, where
1.0 is dead straight. The app checks `/info` for it and falls back to fast
when it is missing, through the same gate as the avoid toggles.

`ch.disable` means a curvy request runs without the contraction hierarchy
(flexible mode), so it costs the server far more CPU and time than a fast one,
and the app makes a second, fast request alongside it for the detour-cost line.
No landmark preparation (`profiles_lm`) is configured to speed that up.

## Backups

Two volumes matter and losing either is unrecoverable:

- `postgres-data` — every trip, trace, group and shared route.
- `keycloak-db-data` — every account. There is no local registration to fall back
  on, so losing this means nobody can log in, and the rows in `postgres-data`
  belong to subjects that no longer exist.

Back up a third, with the same care as your secrets:

- `api-dataprotection` — the key ring that encrypts riders' stored HERE traffic
  keys (#802). Losing it is recoverable: a rider whose phone still holds the key
  uploads it again on the next sync, and one whose phones don't types it again.
  A `postgres-data` dump alone cannot decrypt those keys. The ring is plain XML
  with no key encryptor, so anyone who can read this volume can decrypt every
  stored HERE key: treat it, and any backup of it, as sensitive as the keys.

`keycloak-data`, `redis-data`, `osm-data`, `graphhopper-data`, `photon-data` and
`maxspeed-pip-cache` are caches and downloads — safe to drop. GraphHopper and
Photon rebuild theirs on the next `up` (the long first boot again), so snapshot
them if that wait matters.

## What is still missing

- **No importer for an existing `detour.db`.** Moving off the Python server means
  starting fresh, and there is no way to carry passwords across regardless —
  Keycloak owns them now and never saw the old hashes.
- **No reverse proxy in the base file.** Traefik, Caddy and nginx all work;
  picking one for you would mean picking your TLS story too. The `proxy` and
  `cloudflare` layers are options, not the default — see
  [CLOUDFLARE.md](CLOUDFLARE.md) if you want a tunnel, which needs no open port
  and terminates TLS for you.
- **No prebuilt routing graphs.** Every `+routing` first boot builds the graph
  from scratch. Sub-project 2 adds downloadable per-region tarballs and a
  `~4 GB` runtime; until then `france` / `germany` need a real build box.
- **Multi-country search.** `PHOTON_REGION` is one country. Multi-country is the
  image's experimental mode, deferred to sub-project 2.

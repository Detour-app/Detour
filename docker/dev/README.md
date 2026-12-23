# Local development stack

Everything the backend talks to. The backend itself is not in here — run
`Detour.Api` from your IDE or with `dotnet run`, pointed at these.

```bash
docker compose -f docker/dev/docker-compose.yml up -d
```

## Canonical ports

These are fixed. If one is taken, kill whatever is holding it — do not move the
service. Keycloak bakes its issuer and redirect URIs into the realm, so
renumbering it means wiping the `keycloak-db` volume and re-importing.

Detour owns the **74xx–75xx block**, deliberately clear of the defaults
(5432, 6379, 8080) so it can coexist with whatever else is running on the same
machine. Nothing here uses a stock port.

| Service | Port | Also at |
|---|---|---|
| Traefik | 7000 | dashboard on 7090 |
| Grafana | 7440 | `http://grafana.localhost:7000` |
| OTLP gRPC | 7441 | what the API exports to |
| OTLP HTTP | 7442 | |
| Detour.Api | 7500 | `http://api.detour.localhost:7000` |
| GraphHopper | 7510 | routing — needs an extract, see below |
| Postgres (app) | 7532 | |
| Redis | 7579 | |
| Keycloak | 7580 | `http://idp.localhost:7000` |

Everything is bound to `127.0.0.1`, not `0.0.0.0`. The stack holds a Keycloak
admin account and an unauthenticated Grafana; neither belongs on your LAN.

## Routing (GraphHopper)

This service exists so the features that need a route can be exercised at a desk:
in-app turn-by-turn, and the routed rather than straight-line distance and ETA on
spin candidates. Without a router those paths cannot run at all —
`RoutingClient` has no public fallback the way `Geocoder` does, so `route` comes
back null and navigation never starts.

Routing is packaged for production too, in
`docker/prod/docker-compose.routing.yml` — same image and version, same config,
and it downloads its own extract for the region you pick. Keep the two configs in
sync.

To exercise spin and in-app navigation on an **emulator** without any of the
setup below, use `tools/dev-rig/up.sh <serial>` instead: it fetches a small
extract (Luxembourg), builds GraphHopper from this config, runs the API with
roads/POIs/speed limits imported, and points the debug build at it. See
[`tools/dev-rig/README.md`](../../tools/dev-rig/README.md).

**It will not start without an OSM extract**, which is not in git — 662 MB of
Belgium. Fetch it once:

```bash
curl -L -o docker/dev/data/graphhopper/belgium-latest.osm.pbf \
  https://download.geofabrik.de/europe/belgium-latest.osm.pbf
```

Swap regions by putting a different `.pbf` there and pointing
`config/graphhopper/config.yml`'s `datareader.file` at it. Routing only answers
inside the extract's bounds; a request outside them comes back as "Cannot find
point", which reads in the app exactly like a routing outage.

First start builds the graph and the contraction hierarchies for both profiles —
minutes, and several GB of heap. That lands in a named volume, so later starts
are seconds. Deleting the volume pays for it again, and so does changing the
extract or the profile set, because the cache is keyed to both. A GraphHopper
major bump does too, and it does not fail gracefully — a graph built by 8.x will
not load on 11, so drop the volume first:

```bash
docker compose -f docker/dev/docker-compose.yml down graphhopper
docker volume rm detour-dev_graphhopper-data
```

The same applies to `graph.encoded_values`: a volume built before `curvature`
was added (#650) has no curvy presets until it is dropped and rebuilt. The
presets themselves are request-time rules, documented in
[`docker/prod/README.md`](../prod/README.md#curvy-routing-presets).

Elevation, for the web planner's profile (#916), is off unless
`GRAPHHOPPER_ELEVATION` in `docker/dev/.env` names a provider (`srtm`, `cgiar`).
Unlike the encoded values, a graph built with the other setting is not served on:
change it only together with dropping `detour-dev_graphhopper-data`, or
GraphHopper crash-loops on startup. See
[`docker/prod/README.md`](../prod/README.md#elevation).

The profile **names** are load-bearing: the app sends `car` and `moto` as the
`profile` query parameter, from `TravelMode.ghProfile`. Renaming either leaves
every routing request 400ing, which surfaces in the app as a null route rather
than as an error you can see.

Point the app at it with `adb reverse tcp:7510 tcp:7510` and a *Routing server*
of `http://localhost:7510` under Settings → Servers & sync. Note the app's own
`url` field outranks the baked-in default, so setting only the build property is
not enough if that field is filled in.

## Keycloak

Realm `detour`, imported from `config/keycloak/detour-realm.json` on first start.

| | |
|---|---|
| Admin console | http://localhost:7580/admin — `admin` / `admin` |
| Dev rider | `rider` / `detour-dev`, holds both realm roles |
| Issuer | `http://localhost:7580/realms/detour` |
| App client | `detour-app` — public, PKCE S256, redirects to `detour://auth/callback` |
| API audience | `detour-api` — bearer-only |

Import runs **once**, on an empty database. Editing the realm file afterwards
changes nothing until you either apply the change in the admin console or wipe
the volume:

```bash
docker compose -f docker/dev/docker-compose.yml down -v keycloak-db keycloak
```

Getting a token by hand (the app uses the authorization-code flow; this is the
shortcut for poking at the API with curl, and it needs
`directAccessGrantsEnabled` turned on for `detour-app` in the console first):

```bash
curl -s -X POST http://localhost:7580/realms/detour/protocol/openid-connect/token -d grant_type=password -d client_id=detour-app -d username=rider -d password=detour-dev
```

## Postgres

Both databases run Postgres 19, which does not start on a volume from 17 or 18.
Dev data is disposable, so remove the two old volumes once. This also re-imports
the Keycloak realm:

```bash
docker compose -f docker/dev/docker-compose.yml rm -sf keycloak db keycloak-db
docker volume rm detour-dev_postgres-data detour-dev_keycloak-db-data
```

A `tools/dev-rig` stack keeps its own volumes under `detour-rig`. Reset those the
same way; the next `up.sh` reloads the road data:

```bash
tools/dev-rig/down.sh
docker volume rm -f detour-rig_postgres-data detour-rig_keycloak-db-data
```

The API connects as `detour`, not as the superuser. That role owns the `detour`
schema and nothing else — it cannot create databases, reach other databases, or
install extensions. The init script that creates it runs once, on an empty data
directory.

```bash
psql postgresql://detour:detour@localhost:7532/detour
```

## Logs

Bounded, always. A full dump of a container that has been up for a day is
several megabytes and tells you nothing the last few minutes would not.

```bash
docker compose -f docker/dev/docker-compose.yml logs --since 5m --tail 100 keycloak
```

#!/usr/bin/env bash
# Record a golden route (T1, docs/NAVIGATION_TEST_BENCH.md): ask a GraphHopper
# for a route with the request the app sends, and save the response as it came
# back, with a sidecar saying which router and extract answered.
#
#   tools/nav-bench/record-golden.sh [--via lat,lon]... <case> <from lat,lon> <to lat,lon> [profile]
#
# Writes testdata/nav/golden/<case>.response.json (the body, byte for byte) and
# <case>.meta.json (router version, import and data dates, extract, points,
# request). The transcript, <case>.expected.txt, is written by the test, not by
# this script: run
#
#   DETOUR_GOLDEN_UPDATE=1 ./gradlew :app:testDebugUnitTest --tests '*GoldenRouteTest*'
#
# and review its diff. Re-record when GraphHopper or the extract changes; the
# transcript diff is then the review.
#
# Env:
#   GH_URL           the router          (default: the dev rig, http://localhost:7510)
#   GOLDEN_EXTRACT   which extract it was built from, for the sidecar
#                    (default: the dev rig's docker/dev/data/rig/osm/source-url)
#
# Pick public places for the points (a station, a town square, a point on a main
# road), never a home: the files are public.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
OUT="$REPO/testdata/nav/golden"
GH_URL="${GH_URL:-http://localhost:7510}"

die() { echo "record-golden: $*" >&2; exit 2; }
usage() { die "usage: record-golden.sh [--via lat,lon]... <case> <from lat,lon> <to lat,lon> [profile]"; }

VIAS=()
while [ "${1:-}" = "--via" ]; do
    [ $# -ge 2 ] || usage
    VIAS+=("$2")
    shift 2
done
[ $# -ge 3 ] && [ $# -le 4 ] || usage
CASE=$1 FROM=$2 TO=$3 PROFILE=${4:-moto}

[[ "$CASE" =~ ^[a-z0-9][a-z0-9-]*$ ]] || die "case name: lowercase letters, digits and dashes"
LATLON='^-?[0-9]+(\.[0-9]+)?,-?[0-9]+(\.[0-9]+)?$'
for p in "$FROM" "${VIAS[@]}" "$TO"; do
    [[ "$p" =~ $LATLON ]] || die "not a lat,lon: $p"
done

EXTRACT="${GOLDEN_EXTRACT:-$(cat "$REPO/docker/dev/data/rig/osm/source-url" 2>/dev/null || true)}"
[ -n "$EXTRACT" ] || die "set GOLDEN_EXTRACT to the extract $GH_URL was built from"

# RoutingClient.routeViaRequest with default preferences and no heading: the
# GET every first route the app asks for is. Same parameters, same order as
# testdata/web-parity/routing/ pins and tools/nav-bench/rules.py sends.
QUERY="/route?profile=$PROFILE&point=$FROM"
for v in "${VIAS[@]}"; do QUERY+="&point=$v"; done
QUERY+="&point=$TO&points_encoded=false&details=max_speed&details=roundabout&details=road_class"

mkdir -p "$OUT"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

curl -fsS --max-time 30 -o "$TMP/info.json" "$GH_URL/info" || die "no /info from $GH_URL"
curl -fsS --max-time 60 -o "$TMP/response.json" "$GH_URL$QUERY" || die "route request failed: $GH_URL$QUERY"

python3 - "$TMP/info.json" "$TMP/response.json" "$TMP/meta.json" "$EXTRACT" "$PROFILE" "$QUERY" \
    "$FROM" "${VIAS[@]}" "$TO" <<'EOF'
import datetime, json, sys

info_path, response_path, meta_path, extract, profile, query, *points = sys.argv[1:]
info = json.load(open(info_path))
response = json.load(open(response_path))
paths = response.get("paths") or []
if not paths:
    sys.exit("record-golden: the router returned no path")
meta = {
    "router": "graphhopper",
    "version": info.get("version"),
    "import_date": info.get("import_date"),
    "data_date": info.get("data_date"),
    "extract": extract,
    "bbox": info.get("bbox"),
    "profile": profile,
    "points": [[float(x) for x in p.split(",")] for p in points],
    "request": query,
    "recorded": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
}
with open(meta_path, "w") as f:
    json.dump(meta, f, indent=2)
    f.write("\n")
p = paths[0]
print(f"{len(p['instructions'])} instructions, {p['distance'] / 1000:.1f} km, "
      f"GraphHopper {meta['version']}, imported {meta['import_date']}")
EOF

mv "$TMP/response.json" "$OUT/$CASE.response.json"
mv "$TMP/meta.json" "$OUT/$CASE.meta.json"
echo "wrote $OUT/$CASE.response.json and $CASE.meta.json"

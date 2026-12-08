#!/usr/bin/env bash
# Rules-of-the-road check (T2, docs/NAVIGATION_TEST_BENCH.md): build every
# scenario in testdata/nav/rules into one .osm, start GraphHopper on it with the
# repo's dev config, check each expectation, stop it again.
#
#   tools/nav-bench/run.sh            exit 0 when every expectation holds
#   tools/nav-bench/run.sh --keep     leave GraphHopper up (port 7520) to poke at
#
# Needs docker and python3. Nothing is downloaded but the GraphHopper image.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
OUT="${NAV_BENCH_OUT:-$HERE/out}"
PORT="${NAV_BENCH_PORT:-7520}"
PROJECT=detour-navbench
KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

die() { echo "nav-bench: $*" >&2; exit 2; }

python3 "$HERE/rules.py" build "$REPO/testdata/nav/rules" "$OUT"

# The dev config with the extract swapped, as tools/dev-rig/up.sh does, and
# subnetwork removal off: every scenario is an island of a few edges, which
# GraphHopper would otherwise delete as an unreachable fragment.
sed -e 's|^\(  datareader\.file:\).*|\1 /osm/rules.osm|' \
    -e '/^  datareader\.file:/a\  prepare.min_network_size: 0' \
    "$REPO/docker/dev/config/graphhopper/config.yml" > "$OUT/graphhopper-config.yml"
grep -q '^  datareader.file: /osm/rules.osm$' "$OUT/graphhopper-config.yml" \
    || die "could not rewrite datareader.file in the dev GraphHopper config — has its layout changed?"

# The image the dev stack pins, so the bench never tests another version.
GH_IMAGE=$(sed -n 's/^ *image: *\(israelhikingmap\/graphhopper:[^ ]*\).*/\1/p' \
    "$REPO/docker/dev/services/graphhopper.yml" | head -1)
[ -n "$GH_IMAGE" ] || die "no GraphHopper image in docker/dev/services/graphhopper.yml"

export NAV_BENCH_OUT="$OUT" NAV_BENCH_PORT="$PORT" NAV_BENCH_REPO="$REPO" NAV_BENCH_GH_IMAGE="$GH_IMAGE"
compose() { docker compose -p "$PROJECT" -f "$HERE/compose.yml" "$@"; }

compose down -v >/dev/null 2>&1 || true
[ "$KEEP" = 1 ] || trap 'compose down -v >/dev/null 2>&1' EXIT
compose up -d

echo "nav-bench: waiting for $GH_IMAGE to build the graph"
deadline=$(( $(date +%s) + 300 ))
until curl -fsS "http://127.0.0.1:$PORT/health" >/dev/null 2>&1; do
    if [ "$(date +%s)" -ge "$deadline" ]; then
        compose logs --tail 40 graphhopper >&2
        die "GraphHopper not healthy after 5 min"
    fi
    sleep 3
done

python3 "$HERE/rules.py" check "$OUT/queries.json" "http://127.0.0.1:$PORT"

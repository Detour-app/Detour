#!/bin/sh
# Write <OSM_DIR>/region.resolved.osm.pbf from region.osm.pbf: the same extract
# with maxspeed filled from the Belgian maxspeed:type (resolve_maxspeed.py,
# #1211), which is what GraphHopper imports.
#
# Runs at every `up`, so it does nothing when the resolved file is newer than the
# extract and was written by this version of the resolver (the .key file).
#
# Env:
#   OSM_DIR      where the extract is               (default /osm)
#   SCRIPTS_DIR  the resolver and its requirements  (default /scripts)
set -eu

OSM_DIR="${OSM_DIR:-/osm}"
SCRIPTS_DIR="${SCRIPTS_DIR:-/scripts}"
SRC="$OSM_DIR/region.osm.pbf"
DEST="$OSM_DIR/region.resolved.osm.pbf"
KEY="$DEST.key"

WANT="$(cat "$SCRIPTS_DIR/resolve_maxspeed.py" "$SCRIPTS_DIR/requirements-maxspeed.txt" | sha256sum | cut -d' ' -f1)"

if [ -f "$DEST" ] && [ "$DEST" -nt "$SRC" ] && [ "$(cat "$KEY" 2>/dev/null)" = "$WANT" ]; then
    echo "resolved extract up to date, not resolved again"
    exit 0
fi

rm -f "$KEY"
pip install -q --root-user-action=ignore -r "$SCRIPTS_DIR/requirements-maxspeed.txt"
echo "resolving maxspeed:type into $DEST"
# The output name must end in .osm.pbf; the resolver writes it atomically.
python3 -I "$SCRIPTS_DIR/resolve_maxspeed.py" "$SRC" "$DEST"
printf '%s\n' "$WANT" > "$KEY"

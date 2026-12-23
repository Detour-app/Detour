#!/usr/bin/env python3
"""Copy an OSM extract, filling maxspeed from the Belgian maxspeed:type (#1211).

Usage: resolve_maxspeed.py <in.osm.pbf|.osm> <out.osm.pbf|.osm>

GraphHopper reads a numeric maxspeed but not maxspeed:type. Only ways without
maxspeed, maxspeed:forward and maxspeed:backward are touched. A value that
names no region (BE:urban, BE:rural) is placed with the region boundaries found
in the extract itself, tested at the way's middle node.
"""

import collections
import os
import sys
import tempfile

import osmium
import shapely

# maxspeed:type values that name their region: the polygons are not consulted.
REGIONAL = {
    "BE-VLG:urban": 50,
    "BE-WAL:urban": 50,
    "BE-BRU:urban": 30,
    "BE-VLG:rural": 70,
    "BE-WAL:rural": 90,
}
# Speed by region for the values that name none, and the speed outside those regions.
UNREGIONED = {
    "BE:urban": ({"BE-BRU": 30}, 50),
    "BE:rural": ({"BE-VLG": 70, "BE-WAL": 90}, None),
}
REGIONS = ("BE-VLG", "BE-WAL", "BE-BRU")
TAGGED = ("maxspeed", "maxspeed:forward", "maxspeed:backward")


def load_regions(path, work):
    """Region code -> polygon, for every admin_level 4 boundary in the extract."""
    # Cut the boundaries out first: assembling areas on the whole extract needs a
    # location for every node in it, which takes hours once that index pages out.
    boundaries = os.path.join(work, "boundaries.osm.pbf")
    with osmium.BackReferenceWriter(boundaries, ref_src=path, overwrite=True) as writer:
        relations = osmium.FileProcessor(path, osmium.osm.RELATION)
        for relation in relations.with_filter(osmium.filter.KeyFilter("ISO3166-2")):
            if relation.tags["ISO3166-2"] in REGIONS and relation.tags.get("admin_level") == "4":
                writer.add(relation)
    areas = (
        osmium.FileProcessor(boundaries)
        .with_areas()
        .with_filter(osmium.filter.EntityFilter(osmium.osm.AREA))
    )
    wkb = osmium.geom.WKBFactory()
    regions = {}
    for area in areas:
        code = area.tags.get("ISO3166-2")
        if code in REGIONS:
            polygon = shapely.from_wkb(wkb.create_multipolygon(area))
            shapely.prepare(polygon)
            regions[code] = polygon
    return regions


def needs_speed(way):
    """The way's maxspeed:type if it has no speed of its own yet, else None."""
    if any(key in way.tags for key in TAGGED):
        return None
    return way.tags.get("maxspeed:type")


def middle_node(way):
    return way.nodes[len(way.nodes) // 2].ref if len(way.nodes) else None


def load_points(path):
    """Node id -> (lon, lat), for the middle node of every way a polygon must place."""
    wanted = osmium.IdTracker()
    ways = osmium.FileProcessor(path, osmium.osm.WAY)
    for way in ways.with_filter(osmium.filter.KeyFilter("maxspeed:type")):
        if needs_speed(way) in UNREGIONED and len(way.nodes):
            wanted.add_node(middle_node(way))
    nodes = osmium.FileProcessor(path, osmium.osm.NODE).with_filter(wanted.id_filter())
    return {node.id: (node.location.lon, node.location.lat) for node in nodes}


def resolve(way, regions, points):
    """(maxspeed, rule name) to add to this way, or None to leave it as it is."""
    kind = needs_speed(way)
    if kind in REGIONAL:
        return REGIONAL[kind], f"{kind} -> {REGIONAL[kind]}"
    if kind not in UNREGIONED:
        return None
    by_region, elsewhere = UNREGIONED[kind]
    point = points.get(middle_node(way))
    region = point and next(
        (code for code, polygon in regions.items() if polygon.contains(shapely.Point(point))),
        None,
    )
    speed = by_region.get(region, elsewhere)
    if speed is None:
        return None
    where = region if region in by_region else "elsewhere"
    return speed, f"{kind} ({where}) -> {speed}"


def convert(source, target):
    """Write target from source and return a Counter of ways changed per rule."""
    if not target.endswith((".pbf", ".osm")):
        raise ValueError(f"output must end in .osm.pbf or .osm: {target}")
    part = target + ".part"
    counts = collections.Counter()
    # Beside the output rather than in /tmp, which is often small or RAM-backed.
    with tempfile.TemporaryDirectory(dir=os.path.dirname(os.path.abspath(target))) as work:
        regions = load_regions(source, work)
    points = load_points(source)
    # Only objects with a maxspeed:type reach Python; the rest are copied in C++.
    processor = osmium.FileProcessor(source).with_filter(
        osmium.filter.KeyFilter("maxspeed:type")
    )
    output = osmium.io.File(part, "pbf" if target.endswith(".pbf") else "osm")
    try:
        with osmium.SimpleWriter(output, header=processor.header, overwrite=True) as writer:
            processor.handler_for_filtered(writer)
            for obj in processor:
                change = resolve(obj, regions, points) if obj.is_way() else None
                if change is None:
                    writer.add(obj)
                else:
                    speed, rule = change
                    writer.add_way(obj.replace(tags={**dict(obj.tags), "maxspeed": str(speed)}))
                    counts[rule] += 1
        os.replace(part, target)
    finally:
        if os.path.exists(part):
            os.remove(part)
    return counts


def main(argv):
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    counts = convert(argv[1], argv[2])
    for rule, count in sorted(counts.items()):
        print(f"{count:8d}  {rule}")
    print(f"{sum(counts.values()):8d}  total")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

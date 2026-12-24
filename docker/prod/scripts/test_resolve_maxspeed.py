"""python3 -m unittest discover -s docker/prod/scripts -p 'test_*.py'"""

import os
import tempfile
import unittest

import osmium

import resolve_maxspeed

# One square of 1 degree per region, side by side along the equator.
SQUARES = {"BE-VLG": 0, "BE-WAL": 2, "BE-BRU": 4}
OUTSIDE = 10


def extract(ways, squares=SQUARES):
    """OSM XML holding the region boundaries and one short way per (x, tags)."""
    nodes, way_xml, relations = [], [], []
    node_id = 0

    def node(lon, lat):
        nonlocal node_id
        node_id += 1
        nodes.append(f'<node id="{node_id}" version="1" lat="{lat}" lon="{lon}"/>')
        return node_id

    def way(way_id, refs, tags):
        body = "".join(f'<nd ref="{ref}"/>' for ref in refs)
        body += "".join(f'<tag k="{k}" v="{v}"/>' for k, v in tags.items())
        way_xml.append(f'<way id="{way_id}" version="1">{body}</way>')

    for number, (code, x) in enumerate(squares.items(), start=1):
        ring = [node(x, 0), node(x + 1, 0), node(x + 1, 1), node(x, 1)]
        way(1000 + number, ring + ring[:1], {})
        tags = {"type": "boundary", "boundary": "administrative", "admin_level": "4", "ISO3166-2": code}
        relations.append(
            f'<relation id="{number}" version="1">'
            f'<member type="way" ref="{1000 + number}" role="outer"/>'
            + "".join(f'<tag k="{k}" v="{v}"/>' for k, v in tags.items())
            + "</relation>"
        )
    for way_id, (x, tags) in enumerate(ways, start=1):
        way(way_id, [node(x + 0.4, 0.5), node(x + 0.5, 0.5), node(x + 0.6, 0.5)], tags)
    way_xml.sort(key=lambda xml: int(xml.split('"')[1]))
    return '<osm version="0.6">' + "".join(nodes + way_xml + relations) + "</osm>"


class ResolveMaxspeedTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = directory.name

    def run_on(self, ways, squares=SQUARES, suffix=".osm"):
        """Convert the fixture, return (tags of each given way, counts)."""
        source = os.path.join(self.directory, "in.osm")
        target = os.path.join(self.directory, "out" + suffix)
        with open(source, "w") as handle:
            handle.write(extract(ways, squares))
        counts = resolve_maxspeed.convert(source, target)
        written = {
            obj.id: dict(obj.tags) for obj in osmium.FileProcessor(target) if obj.is_way()
        }
        self.assertEqual(sorted(os.listdir(self.directory)), sorted(["in.osm", "out" + suffix]))
        return [written[number] for number in range(1, len(ways) + 1)], counts

    def speeds(self, cases, **kwargs):
        ways = [(x, {"highway": "residential", "maxspeed:type": kind}) for x, kind, _ in cases]
        written, _ = self.run_on(ways, **kwargs)
        for (x, kind, expected), tags in zip(cases, written):
            with self.subTest(kind=kind, x=x):
                self.assertEqual(tags.get("maxspeed"), expected)
                self.assertEqual(tags["maxspeed:type"], kind)

    def test_a_value_naming_its_region_ignores_the_polygon(self):
        self.speeds([
            (OUTSIDE, "BE-VLG:urban", "50"),
            (OUTSIDE, "BE-WAL:urban", "50"),
            (OUTSIDE, "BE-BRU:urban", "30"),
            (OUTSIDE, "BE-VLG:rural", "70"),
            (OUTSIDE, "BE-WAL:rural", "90"),
            (SQUARES["BE-WAL"], "BE-VLG:rural", "70"),
        ])

    def test_bare_values_use_the_region_of_the_way(self):
        self.speeds([
            (SQUARES["BE-BRU"], "BE:urban", "30"),
            (SQUARES["BE-VLG"], "BE:urban", "50"),
            (SQUARES["BE-WAL"], "BE:urban", "50"),
            (OUTSIDE, "BE:urban", "50"),
            (SQUARES["BE-VLG"], "BE:rural", "70"),
            (SQUARES["BE-WAL"], "BE:rural", "90"),
            (SQUARES["BE-BRU"], "BE:rural", None),
            (OUTSIDE, "BE:rural", None),
        ])

    def test_an_extract_without_boundaries(self):
        self.speeds([(0, "BE:urban", "50"), (0, "BE:rural", None)], squares={})

    def test_other_types_stay_untagged(self):
        self.speeds([
            (0, kind, None)
            for kind in ("BE:motorway", "BE:zone30", "BE:living_street", "NL:urban", "FR:rural")
        ])

    def test_a_way_with_a_speed_is_not_overwritten(self):
        tagged = [
            {"maxspeed:type": "BE-VLG:urban", key: "20"}
            for key in ("maxspeed", "maxspeed:forward", "maxspeed:backward")
        ]
        written, counts = self.run_on([(0, tags) for tags in tagged] + [(0, {"highway": "track"})])
        self.assertEqual(written, tagged + [{"highway": "track"}])
        self.assertEqual(counts, {})

    def test_pbf_output_and_counts(self):
        written, counts = self.run_on(
            [(0, {"maxspeed:type": "BE:rural"}), (2, {"maxspeed:type": "BE:rural"})],
            suffix=".osm.pbf",
        )
        self.assertEqual([tags["maxspeed"] for tags in written], ["70", "90"])
        self.assertEqual(counts, {"BE:rural (BE-VLG) -> 70": 1, "BE:rural (BE-WAL) -> 90": 1})

    def test_an_unknown_output_format_is_refused(self):
        with self.assertRaises(ValueError):
            resolve_maxspeed.convert("in.osm", os.path.join(self.directory, "out.xml"))


if __name__ == "__main__":
    unittest.main()

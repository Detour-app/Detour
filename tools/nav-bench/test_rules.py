"""Offline tests for rules.py: scenario parsing, the .osm it builds, and how it
judges a GraphHopper answer. No router needed; run with

    python3 -m unittest discover -s tools/nav-bench
"""

import contextlib
import io
import math
import json
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

import rules

REPO = Path(__file__).resolve().parents[2]
SCENARIOS = REPO / "testdata" / "nav" / "rules"

SIMPLE = """
map:
a---x---b
|       |
c-------d

way axb highway=residential name=Tagged access=no
way ac highway=residential
way cd highway=residential
way db highway=residential
node x barrier=bollard
route moto a -> b : exactly "a c d b"
route car a -> b heading=90 : refused
"""


def answer(scenario, letters, instructions=(), max_speed=()):
    """A GraphHopper /route body whose polyline visits [letters] in order."""
    osm, queries = rules.build([scenario])
    nodes = queries[0]["nodes"]
    coords = [[nodes[ch][1], nodes[ch][0]] for ch in letters]
    return {
        "paths": [{
            "points": {"coordinates": coords},
            "instructions": [{"text": t, "sign": s} for t, s in instructions],
            "details": {"max_speed": [list(m) for m in max_speed]},
        }]
    }, nodes


class ParseTest(unittest.TestCase):

    def test_every_checked_in_scenario_parses_and_builds(self):
        scenarios = rules.load_dir(SCENARIOS)
        osm, queries = rules.build(scenarios)
        root = ET.fromstring(osm)
        ids = [(el.tag, el.get("id")) for el in root]
        self.assertEqual(len(ids), len(set(ids)), "duplicate OSM ids")
        node_ids = {el.get("id") for el in root.iter("node")}
        way_ids = {el.get("id") for el in root.iter("way")}
        for nd in root.iter("nd"):
            self.assertIn(nd.get("ref"), node_ids)
        for member in root.iter("member"):
            self.assertIn(member.get("ref"), way_ids if member.get("type") == "way" else node_ids)
        self.assertGreater(len(queries), 20)

    def test_letters_become_metres_on_the_grid(self):
        sc = rules.parse(SIMPLE, "simple")
        self.assertEqual(sc.nodes["a"], (0.0, 0.0))
        self.assertEqual(sc.nodes["b"], (80.0, 0.0))
        self.assertEqual(sc.nodes["c"], (0.0, -40.0))  # third row: the "|" row is between

    def test_a_restriction_on_an_unsplit_way_is_refused(self):
        text = """
map:
b-c-d
  |
  a

way bcd highway=secondary
way ca highway=secondary
restriction no_left_turn from=bcd via=c to=ca
"""
        with self.assertRaisesRegex(rules.ScenarioError, "split the way"):
            rules.parse(text, "bad")

    def test_a_known_issue_number_is_not_read_as_a_comment(self):
        sc = rules.parse('map:\na-b\n\nway ab highway=residential  # note\nroute car a -> b : known "#12" refused\n', "k")
        self.assertEqual(sc.queries[0].expectation, 'known "#12" refused')

    def test_an_unknown_expectation_is_refused(self):
        with self.assertRaises(rules.ScenarioError):
            rules.parse(SIMPLE.replace("refused", "teleports"), "bad")

    def test_a_vehicle_specific_restriction_replaces_the_plain_tag(self):
        sc = rules.load_dir(SCENARIOS)
        by_name = {s.name: s for s in sc}
        osm, _ = rules.build([by_name["restriction-motorcycle"]])
        rel = ET.fromstring(osm).find("relation")
        keys = {t.get("k"): t.get("v") for t in rel.iter("tag")}
        self.assertNotIn("restriction", keys)
        self.assertEqual(keys["restriction:motorcycle"], "no_left_turn")


class BuildTest(unittest.TestCase):

    def test_scenarios_land_in_cells_far_apart(self):
        a = rules.cell_origin(0)
        b = rules.cell_origin(1)
        self.assertGreater(math.hypot((a[0] - b[0]) * 111_320, (a[1] - b[1]) * 69_000), 5_000)

    def test_all_nodes_come_before_all_ways_and_all_relations(self):
        scenarios = rules.load_dir(SCENARIOS)
        osm, _ = rules.build(scenarios)
        kinds = [child.tag for child in ET.fromstring(osm)]
        self.assertEqual(kinds, sorted(kinds, key=["node", "way", "relation"].index))

    def test_tags_and_queries_carry_through(self):
        osm, queries = rules.build([rules.parse(SIMPLE, "simple")])
        root = ET.fromstring(osm)
        way = root.find("way")
        self.assertEqual([nd.get("ref") for nd in way.iter("nd")],
                         [str(rules.node_id(0, ch)) for ch in "axb"])
        self.assertIn(("access", "no"), [(t.get("k"), t.get("v")) for t in way.iter("tag")])
        self.assertEqual(queries[1]["heading"], 90)
        json.dumps(queries)  # must serialise for queries.json

    def test_the_request_is_the_apps_with_a_heading_when_asked(self):
        _, queries = rules.build([rules.parse(SIMPLE, "simple")])
        plain = rules.request_url("http://gh:8989/", queries[0])
        self.assertIn("/route?profile=moto&point=", plain)
        self.assertIn("details=max_speed&details=roundabout&details=road_class", plain)
        self.assertNotIn("heading", plain)
        headed = rules.request_url("http://gh:8989", queries[1])
        self.assertIn("ch.disable=true&heading=90&heading_penalty=300", headed)


class JudgeTest(unittest.TestCase):

    def setUp(self):
        self.sc = rules.parse(SIMPLE, "simple")

    def test_route_shape_expectations(self):
        body, nodes = answer(self.sc, "acdb")
        self.assertTrue(rules.judge('exactly "a c d b"', 200, body, nodes)[0])
        self.assertTrue(rules.judge('via "c d"', 200, body, nodes)[0])
        self.assertFalse(rules.judge('via "a x"', 200, body, nodes)[0])
        self.assertTrue(rules.judge('not via "a x b"', 200, body, nodes)[0])
        ok, seen = rules.judge('exactly "a x b"', 200, body, nodes)
        self.assertFalse(ok)
        self.assertEqual(seen, "route a c d b")

    def test_vertices_between_nodes_are_skipped(self):
        body, nodes = answer(self.sc, "acdb")
        a, c = body["paths"][0]["points"]["coordinates"][:2]
        body["paths"][0]["points"]["coordinates"].insert(1, [(a[0] + c[0]) / 2, (a[1] + c[1]) / 2])
        self.assertTrue(rules.judge('exactly "a c d b"', 200, body, nodes)[0])

    def test_a_node_the_polyline_dropped_from_a_straight_stretch_still_counts(self):
        coords = [[2.0, 51.5], [2.002, 51.5]]
        nodes = {"a": (51.5, 2.0), "b": (51.5, 2.001), "c": (51.5, 2.002), "x": (51.5001, 2.001)}
        self.assertEqual(rules.node_sequence(coords, nodes), ("abc", [0.0, 0.5, 1.0]))

    def test_refused_means_http_400(self):
        nodes = rules.build([self.sc])[1][0]["nodes"]
        self.assertTrue(rules.judge("refused", 400, {"message": "no path"}, nodes)[0])
        body, _ = answer(self.sc, "axb")
        self.assertFalse(rules.judge("refused", 200, body, nodes)[0])
        self.assertFalse(rules.judge('via "a"', 400, {"message": "no path"}, nodes)[0])

    def test_instruction_expectations(self):
        body, nodes = answer(self.sc, "axb", instructions=[("Continue onto Tagged", 0), ("Arrive", 4)])
        self.assertTrue(rules.judge('says "onto Tagged"', 200, body, nodes)[0])
        self.assertTrue(rules.judge("signs 0,4", 200, body, nodes)[0])
        self.assertFalse(rules.judge("signs 0,-2,4", 200, body, nodes)[0])

    def test_max_speed_reads_the_detail_over_that_stretch(self):
        body, nodes = answer(self.sc, "axb", max_speed=[(0, 1, 70.0), (1, 2, None)])
        self.assertTrue(rules.judge('max_speed "a x" 70', 200, body, nodes)[0])
        self.assertTrue(rules.judge('max_speed "x b" null', 200, body, nodes)[0])
        self.assertFalse(rules.judge('max_speed "a x" 50', 200, body, nodes)[0])
        self.assertFalse(rules.judge('max_speed "c d" 50', 200, body, nodes)[0])

    def test_a_known_failure_passes_the_run_until_it_is_fixed(self):
        query = {"scenario": "s", "line": 1, "profile": "car", "from": (51.5, 2.0), "to": (51.5, 2.1),
                 "heading": None, "expect": 'known "#12" refused', "nodes": {}}
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(rules.check([query], "http://x", lambda _: (500, {})), 0)
            self.assertEqual(rules.check([query], "http://x", lambda _: (400, {})), 1)

    def test_check_reports_and_exits_non_zero_on_a_failure(self):
        _, queries = rules.build([self.sc])
        body, _ = answer(self.sc, "axb")
        # The router took the banned road and answered the refused query.
        code = rules.check(queries, "http://gh", fetch_fn=lambda url: (200, body))
        self.assertEqual(code, 1)


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""python3 tools/nav-bench/audit/test_audit.py"""
import unittest

import audit


def path(**override):
    """North 111 m, then right (east) at vertex 1: a route with nothing wrong."""
    line = [[6.0, 49.999], [6.0, 50.0], [6.0015, 50.0]]
    legs = [audit.haversine(line[0], line[1]), audit.haversine(line[1], line[2])]
    base = {
        "distance": sum(legs),
        "points": {"coordinates": line},
        "instructions": [
            {"sign": 0, "interval": [0, 1], "distance": legs[0], "text": "Continue"},
            {"sign": 2, "interval": [1, 2], "distance": legs[1], "text": "Turn right"},
            {"sign": 4, "interval": [2, 2], "distance": 0, "text": "Arrive"},
        ],
        "details": {
            "max_speed": [[0, 2, 50]],
            "intersection": [[1, 2, {"bearings": [90, 180, 270], "entries": [True, False, True]}]],
        },
    }
    base.update(override)
    return base


def names(p):
    return [name for name, *_ in audit.check(p)]


class CheckTest(unittest.TestCase):
    def test_clean_route(self):
        self.assertEqual([], names(path()))

    def test_wrong_side(self):
        p = path()
        p["instructions"][1]["sign"] = -2
        self.assertEqual(["sign-side"], names(p))

    def test_short_jog_at_the_junction_is_a_turn(self):
        # 5 m east at the junction, then north again: flat over 15 m, a right turn at the vertex.
        line = [[6.0, 49.999], [6.0, 50.0], [6.00007, 50.0], [6.00007, 50.001]]
        total = audit.length(line, 0, 3)
        p = path(points={"coordinates": line}, distance=total, instructions=[
            {"sign": 0, "interval": [0, 1], "distance": audit.length(line, 0, 1), "text": "Continue"},
            {"sign": 2, "interval": [1, 3], "distance": audit.length(line, 1, 3), "text": "Turn right"},
            {"sign": 4, "interval": [3, 3], "distance": 0, "text": "Arrive"},
        ])
        p["details"]["max_speed"] = [[0, 3, 50]]
        self.assertEqual([], names(p))

    def test_jog_that_bends_left_later_is_still_a_right(self):
        # Right at the vertex, then north-west: left over 15 m, so only the far reading disagrees.
        line = [[6.0, 49.999], [6.0, 50.0], [6.00007, 50.0], [5.99974, 50.0003]]
        p = path(points={"coordinates": line}, distance=audit.length(line, 0, 3), instructions=[
            {"sign": 0, "interval": [0, 1], "distance": audit.length(line, 0, 1), "text": "Continue"},
            {"sign": 2, "interval": [1, 3], "distance": audit.length(line, 1, 3), "text": "Turn right"},
            {"sign": 4, "interval": [3, 3], "distance": 0, "text": "Arrive"},
        ])
        p["details"]["max_speed"] = [[0, 3, 50]]
        self.assertLess(audit.turn_angle(line, 1), -20)
        self.assertEqual([], names(p))

    def test_turn_on_a_straight_line(self):
        p = path()
        p["points"]["coordinates"][2] = [6.0, 50.001]
        p["distance"] = audit.length(p["points"]["coordinates"], 0, 2)
        p["instructions"][1]["distance"] = p["distance"] - p["instructions"][0]["distance"]
        self.assertEqual(["sign-flat"], names(p))

    def test_turn_where_two_edges_meet(self):
        p = path()
        p["details"]["intersection"][0][2] = {"bearings": [90, 180], "entries": [True, False]}
        self.assertEqual(["phantom-turn"], names(p))

    def test_gap_in_intervals_and_missing_finish(self):
        p = path()
        p["instructions"] = p["instructions"][:2]
        p["instructions"][1]["interval"] = [2, 2]
        self.assertIn("intervals", names(p))
        self.assertIn("finish", names(p))

    def test_edge_closed_to_cars(self):
        p = path()
        p["details"]["car_access"] = [[0, 2, False]]
        self.assertEqual(["car-access"], names(p))

    def test_ring_exit_count(self):
        side = {"bearings": [0, 90, 180], "entries": [True, True, False], "in": 2, "out": 0}
        ring = {"bearings": [0, 90, 180], "entries": [True, False, False], "in": 2, "out": 0}
        p = {"details": {"roundabout": [[1, 4, True]], "intersection": [[1, 2, ring], [2, 3, side], [3, 4, side]]}}
        # Vertices 2 and 3 each pass one side road, then the exit taken at 4.
        self.assertEqual(3, audit.ring_exits(p, 1))
        # A side road at the entry vertex itself is an exit too.
        p["details"]["intersection"][0][2] = side
        self.assertEqual(4, audit.ring_exits(p, 1))


class ReferenceTest(unittest.TestCase):
    def test_decode_polyline6(self):
        # (lat, lon) 38.5,-120.2 then 40.7,-120.95, the polyline format's own example at 1e6.
        line = audit.decode_polyline6("_izlhA~rlgdF_{geC~ywl@")
        self.assertEqual([[-120.2, 38.5], [-120.95, 40.7]], line)

    def test_frechet_of_parallel_lines(self):
        a, b = [[6.0, 50.0], [6.0, 50.01]], [[6.01, 50.0], [6.01, 50.01]]
        self.assertAlmostEqual(715, audit.frechet(a, b), delta=5)
        self.assertEqual(0, audit.frechet(a, a))

    def test_disagreements(self):
        p = path(time=600_000)
        same = p["points"]["coordinates"]
        far = [[6.03, 49.999], [6.03, 50.0]]
        self.assertEqual([], audit.disagreements(p, 590, same))
        self.assertEqual(["ref-time"], [n for n, *_ in audit.disagreements(p, 1000, far)])
        self.assertEqual(["ref-time", "ref-path"], [n for n, *_ in audit.disagreements(p, 300, far)])

    def test_usual_time_ratio_is_not_a_disagreement(self):
        p = path(time=600_000)
        line = p["points"]["coordinates"]
        pending = [("car", p, 1000, line, f"1:{n}", {}) for n in range(3)]
        self.assertEqual([], audit.compare(pending))
        odd = audit.compare(pending + [("car", p, 600, line, "1:3", {})])
        self.assertEqual([("ref-time", "1:3")], [(f[0], f[3]) for f in odd])


if __name__ == "__main__":
    unittest.main()

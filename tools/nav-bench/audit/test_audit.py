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
        node = {"bearings": [0, 90, 180], "entries": [True, True, False], "in": 2, "out": 1}
        p = {"details": {"roundabout": [[1, 4, True]], "intersection": [[1, 2, node], [2, 3, node], [3, 4, node]]}}
        # Vertices 2 and 3 each pass one side road, then the exit taken at 4.
        self.assertEqual(3, audit.ring_exits(p, 1))


if __name__ == "__main__":
    unittest.main()

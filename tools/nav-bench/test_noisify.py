"""Offline tests for noisify.py."""

import math
import random
import unittest
from pathlib import Path

import noisify

REPO = Path(__file__).resolve().parents[2]


def metres(a, b):
    dlat = (a[1] - b[1]) * noisify.M_PER_DEG_LAT
    dlon = (a[0] - b[0]) * noisify.M_PER_DEG_LAT * math.cos(math.radians(a[1]))
    return math.hypot(dlat, dlon)


class NoisifyTest(unittest.TestCase):

    def setUp(self):
        self.route = noisify.read_route(REPO / "tools/mocklocation/routes/turn-circle.txt")

    def test_reads_the_checked_in_route_format(self):
        self.assertGreater(len(self.route), 100)
        lon, lat = self.route[0]
        self.assertTrue(-180 <= lon <= 180 and -90 <= lat <= 90)

    def test_keeps_one_fix_per_line_and_the_scatter_matches_the_model(self):
        noisy = noisify.noisify(self.route, noisify.MODELS["open-sky"], random.Random(7))
        self.assertEqual(len(noisy), len(self.route))
        errors = [metres(a, b) for a, b in zip(self.route, noisy)]
        rms = math.sqrt(sum(e * e for e in errors) / len(errors))
        # white 3 m and bias 3 m per axis: about 6 m radial RMS
        self.assertTrue(3.0 < rms < 10.0, rms)
        self.assertLess(max(errors), 30.0)

    def test_urban_has_multipath_jumps(self):
        noisy = noisify.noisify(self.route * 4, noisify.MODELS["urban"], random.Random(3))
        self.assertGreater(max(metres(a, b) for a, b in zip(self.route * 4, noisy)), 30.0)

    def test_a_seed_reproduces(self):
        a = noisify.noisify(self.route, noisify.MODELS["urban"], random.Random(5))
        b = noisify.noisify(self.route, noisify.MODELS["urban"], random.Random(5))
        self.assertEqual(a, b)


if __name__ == "__main__":
    unittest.main()

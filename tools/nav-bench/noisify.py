#!/usr/bin/env python3
"""Add GPS error to a replay route, so a device replay sees what a receiver sees.

    noisify.py <route.txt> <out.txt> [--model good|open-sky|urban] [--seed N]

A route file is one `lon lat` per line, one line per fix interval
(tools/mocklocation/routes/README.md). The checked-in drives are resampled
and the stored traces decimated, which leaves them smoother than any real
receiver; navigation bugs that live in GPS scatter never show on them. This
adds the error model the headless drive simulator uses
(app/src/test/.../map/drivesim/GpsErrorModel.kt, same names and numbers):
white noise, a drifting Gauss-Markov bias, and multipath jumps.

One difference to know: MockService derives a fix's speed and course from the
gap to the next line, so on a device the course is as noisy as the position.
A real receiver's course comes from Doppler and is much steadier. A heading
rule (NavPolicy.headingOffRoute) is therefore harsher here than in the field.
Prompt timing and the snap are unaffected.

Standard library only; --seed makes a run reproducible.
"""

import argparse
import math
import random
import sys

M_PER_DEG_LAT = 111_320.0

# white sigma, bias sigma, bias tau (s), multipath p, multipath min/max m, max fixes
MODELS = {
    "good": (2.0, 2.0, 30.0, 0.0, 30.0, 80.0, 2),
    "open-sky": (3.0, 3.0, 30.0, 0.0, 30.0, 80.0, 2),
    "urban": (6.0, 8.0, 30.0, 0.03, 30.0, 80.0, 2),
}


def read_route(path):
    points = []
    with open(path) as f:
        for line in f:
            parts = line.replace(",", " ").replace("\t", " ").split()
            try:
                points.append((float(parts[0]), float(parts[1])))
            except (IndexError, ValueError):
                continue  # MockService skips unparseable lines the same way
    return points


def noisify(points, model, rng, interval_s=1.0):
    white, bias_sigma, tau, p_jump, jump_min, jump_max, jump_fixes = model
    keep = math.exp(-interval_s / tau)
    drive = bias_sigma * math.sqrt(1 - keep * keep)
    bias_e = bias_n = 0.0
    jump_left, jump_e, jump_n = 0, 0.0, 0.0
    out = []
    for lon, lat in points:
        bias_e = bias_e * keep + drive * rng.gauss(0, 1)
        bias_n = bias_n * keep + drive * rng.gauss(0, 1)
        if jump_left == 0 and p_jump > 0 and rng.random() < p_jump:
            jump_left = 1 + rng.randrange(jump_fixes)
            m = jump_min + rng.random() * (jump_max - jump_min)
            d = rng.random() * 2 * math.pi
            jump_e, jump_n = m * math.sin(d), m * math.cos(d)
        e = bias_e + white * rng.gauss(0, 1)
        n = bias_n + white * rng.gauss(0, 1)
        if jump_left > 0:
            e, n = e + jump_e, n + jump_n
            jump_left -= 1
        m_per_lon = M_PER_DEG_LAT * math.cos(math.radians(lat))
        out.append((lon + e / m_per_lon, lat + n / M_PER_DEG_LAT))
    return out


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("route")
    ap.add_argument("out")
    ap.add_argument("--model", choices=sorted(MODELS), default="open-sky")
    ap.add_argument("--seed", type=int, default=1)
    args = ap.parse_args(argv)
    points = read_route(args.route)
    if len(points) < 2:
        print("route has fewer than two points", file=sys.stderr)
        return 2
    noisy = noisify(points, MODELS[args.model], random.Random(args.seed))
    with open(args.out, "w") as f:
        for lon, lat in noisy:
            f.write(f"{lon:.7f} {lat:.7f}\n")
    print(f"{len(noisy)} fixes, model={args.model}, seed={args.seed} -> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

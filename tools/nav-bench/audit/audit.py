#!/usr/bin/env python3
"""Instruction audit (T3 of docs/NAVIGATION_TEST_BENCH.md, #1204).

Routes seeded random pairs on a GraphHopper and checks each answer against
invariants that need no expected output. Writes a markdown report.

The junction, roundabout and street-name checks read GraphHopper's own
`intersection` and `street_name` path details, not the OSM extract: they catch
instructions that disagree with the graph, not a graph that disagrees with OSM.
"""
import argparse
import collections
import json
import math
import random
import statistics
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
FIXTURES = ROOT / "testdata/web-parity/routing"
DETAILS = ["max_speed", "roundabout", "road_class", "road_access", "car_access", "street_name", "intersection"]
BANDS = {"urban": (1, 5), "regional": (10, 40), "long": (80, 120)}  # km, straight line
TURNS = {-3, -2, -1, 1, 2, 3}


def haversine(a, b):
    """Metres between two [lon, lat] points."""
    lon1, lat1, lon2, lat2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    h = math.sin((lat2 - lat1) / 2) ** 2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 2 * 6371000 * math.asin(math.sqrt(h))


def length(line, a, b):
    return sum(haversine(line[k], line[k + 1]) for k in range(a, b))


def bearing(a, b):
    lon1, lat1, lon2, lat2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    y = math.sin(lon2 - lon1) * math.cos(lat2)
    x = math.cos(lat1) * math.sin(lat2) - math.sin(lat1) * math.cos(lat2) * math.cos(lon2 - lon1)
    return math.degrees(math.atan2(y, x))


def turn_angle(line, index, meters=15.0):
    """Heading change at `index` in degrees, positive to the right; None at an end."""
    def reach(step):
        i, walked = index, 0.0
        while 0 <= i + step < len(line) and walked < meters:
            walked += haversine(line[i], line[i + step])
            i += step
        return None if i == index else line[i]

    before, after = reach(-1), reach(1)
    if before is None or after is None:
        return None
    return (bearing(line[index], after) - bearing(before, line[index]) + 180) % 360 - 180


def spans(path, name):
    return path.get("details", {}).get(name, [])


def value_from(path, name, index):
    """The detail value of the segment that starts at vertex `index`."""
    return next((v for a, b, v in spans(path, name) if a <= index < b), None)


def junctions(path):
    return {a: v for a, _, v in spans(path, "intersection")}


def ring_exits(path, entry):
    """Exits passed from the ring entry at `entry` up to and including the one taken."""
    end = next((b for a, b, on in spans(path, "roundabout") if on and a <= entry < b), None)
    if end is None:
        return None
    passed = 0
    for index, node in junctions(path).items():
        # The entry vertex counts: a road can leave the ring where the route joins it.
        if entry <= index < end and any(
            ok for i, ok in enumerate(node["entries"]) if i not in (node.get("in"), node.get("out"))
        ):
            passed += 1
    return passed + 1


def check(path, vias=0):
    """Violations of one route: a list of (invariant, vertex index, detail)."""
    line = path["points"]["coordinates"]
    ins = path["instructions"]
    found = []

    def fail(name, index, detail):
        found.append((name, index, detail))

    edges = [i["interval"] for i in ins]
    if edges[0][0] != 0 or edges[-1][1] != len(line) - 1 or any(a[1] != b[0] for a, b in zip(edges, edges[1:])):
        fail("intervals", 0, "instruction intervals do not cover the polyline contiguously")
    if ins[-1]["sign"] != 4 or sum(i["sign"] == 4 for i in ins) != 1:
        fail("finish", edges[-1][0], "sign 4 is not exactly the last instruction")
    if vias is not None and sum(i["sign"] == 5 for i in ins) != vias:
        fail("via", 0, f"{sum(i['sign'] == 5 for i in ins)} via instructions for {vias} vias")
    total = sum(i["distance"] for i in ins)
    if abs(total - path["distance"]) > max(0.01 * path["distance"], 1):
        fail("distance-sum", 0, f"instructions {total:.0f} m, path {path['distance']:.0f} m")

    nodes = junctions(path)
    for n, i in enumerate(ins):
        sign, start = i["sign"], i["interval"][0]
        if n and sign in TURNS:
            # GraphHopper signs a turn from the first vertex on each side; a rider sees
            # more road. A hit needs both readings to disagree with the sign.
            near, far = turn_angle(line, start, 0.1), turn_angle(line, start)
            if near is not None and far is not None:
                turns = f"'{i['text']}' but the line turns {near:+.0f} deg, {far:+.0f} over 15 m"
                if all(a * sign < 0 and abs(a) > 20 for a in (near, far)):
                    fail("sign-side", start, turns)
                elif abs(sign) >= 2 and all(abs(a) < 15 for a in (near, far)):
                    fail("sign-flat", start, turns)
            node = nodes.get(start)
            if node and len(node["bearings"]) < 3:
                fail("phantom-turn", start, f"'{i['text']}' where only {len(node['bearings'])} edges meet")
        if sign == 6:
            counted = ring_exits(path, start)
            if counted is not None and i.get("exit_number") != counted:
                fail("roundabout-exit", start, f"says exit {i.get('exit_number')}, ring has {counted}")
        if abs(sign) == 8 or sign == -98:
            fail("u-turn", start, i["text"])
        name = i.get("street_name")
        if name and sign not in (4, 5, 6):
            actual = {v for a, b, v in spans(path, "street_name") if a < i["interval"][1] and b > start}
            if actual and name not in actual:
                fail("street-name", start, f"says '{name}', segments are {sorted(filter(None, actual))}")

    # Both profiles are car-based, so an edge closed to cars is a wrong way or a closed road.
    for a, _, v in spans(path, "car_access"):
        if v is False:
            fail("car-access", a, "rides an edge with car_access=false (against a oneway, or closed)")

    # The first and last 200 m are excluded: a destination on a private drive is not a wrong turn.
    for a, b, v in spans(path, "road_access"):
        if str(v).upper() in ("NO", "PRIVATE") and length(line, 0, a) > 200 and length(line, b, len(line) - 1) > 200:
            fail("access", a, f"rides road_access={v}")

    covered = 0.0
    for a, b, kmh in spans(path, "max_speed"):
        if kmh is None:
            continue
        covered += length(line, a, b)
        if not 0 < kmh <= 130:
            fail("speed-value", a, f"max_speed {kmh}")
    share = covered / path["distance"] if path["distance"] else 1
    if share < 0.5:
        fail("speed-coverage", 0, f"max_speed on {share:.0%} of the route")
    return found


def motorway_share(path):
    line = path["points"]["coordinates"]
    metres = sum(length(line, a, b) for a, b, v in spans(path, "road_class") if str(v).upper() == "MOTORWAY")
    return metres / path["distance"] if path["distance"] else 0


def decode_polyline6(text):
    """Valhalla's encoded shape as [lon, lat] points."""
    values, shift, acc = [], 0, 0
    for char in text:
        chunk = ord(char) - 63
        acc |= (chunk & 0x1F) << shift
        shift += 5
        if chunk < 0x20:
            values.append(~(acc >> 1) if acc & 1 else acc >> 1)
            shift, acc = 0, 0
    lat, lon, line = 0, 0, []
    for dlat, dlon in zip(values[::2], values[1::2]):
        lat, lon = lat + dlat, lon + dlon
        line.append([lon / 1e6, lat / 1e6])
    return line


def resample(line, step=100.0):
    """A point every `step` metres along the line, plus both ends."""
    out, since = [line[0]], 0.0
    for a, b in zip(line, line[1:]):
        size = haversine(a, b)
        at = step - since
        while at <= size and size:
            out.append([a[0] + (b[0] - a[0]) * at / size, a[1] + (b[1] - a[1]) * at / size])
            at += step
        since = (since + size) % step
    return out + [line[-1]]


def frechet(a, b):
    """Discrete Frechet distance in metres between two resampled lines."""
    a, b = resample(a), resample(b)
    row = []
    for i, p in enumerate(a):
        new = []
        for j, q in enumerate(b):
            if i and j:
                best = min(row[j], row[j - 1], new[j - 1])
            else:
                best = row[j] if i else new[j - 1] if j else 0.0
            new.append(max(best, haversine(p, q)))
        row = new
    return row[-1]


def reference_route(url, profile, points):
    """(seconds, line) from a Valhalla for the same [lon, lat] points."""
    body = {"locations": [{"lon": p[0], "lat": p[1]} for p in points],
            "costing": "motorcycle" if profile == "moto" else "auto"}
    req = urllib.request.Request(url + "/route", json.dumps(body).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as res:
        trip = json.load(res)["trip"]
    return trip["summary"]["time"], [p for leg in trip["legs"] for p in decode_polyline6(leg["shape"])]


def disagreements(path, seconds, line, scale=1.0):
    """Differences from the reference route worth a human look; not failures.

    `scale` is the run's usual ours/reference time ratio. The two routers assume
    different speeds, so only a route far from that ratio says anything.
    """
    ours, theirs = path["time"] / 1000, seconds * scale
    times = f"{ours / 60:.1f} min, reference {seconds / 60:.1f} min (usual ratio {scale:.2f})"
    found = []
    if min(ours, theirs) > 0 and max(ours, theirs) / min(ours, theirs) > 1.5:
        found.append(("ref-time", 0, times))
    if theirs < ours:
        apart = frechet(path["points"]["coordinates"], line)
        if apart > 1000:
            found.append(("ref-path", 0, f"{apart / 1000:.1f} km apart; {times}"))
    return found


def compare(pending):
    """Findings for [(profile, path, reference seconds, reference line, route, body)]."""
    ratios = collections.defaultdict(list)
    for profile, path, seconds, *_ in pending:
        if seconds:
            ratios[profile].append(path["time"] / 1000 / seconds)
    found = []
    for profile, path, seconds, line, route, body in pending:
        scale = statistics.median(ratios[profile]) if ratios[profile] else 1.0
        found += [(name, detail, path["points"]["coordinates"][index], route, body)
                  for name, index, detail in disagreements(path, seconds, line, scale)]
    return found


def custom_model(fixture):
    return json.loads((FIXTURES / f"{fixture}.expected.json").read_text())["body"]["custom_model"]


def variants():
    """(label, profile, custom model). The models are the app's, from the parity fixtures."""
    return [
        ("car", "car", None),
        ("moto", "moto", None),
        ("moto-balanced", "moto", custom_model("moto-balanced")),
        ("moto-curvy-avoid", "moto", custom_model("moto-curvy-avoid")),
    ]


def request(router, body):
    req = urllib.request.Request(
        router + "/route", json.dumps(body).encode(), {"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(req, timeout=60) as res:
        return json.load(res)["paths"][0]


def build_body(rng, bbox, band, profile, model, spin):
    west, south, east, north = bbox
    start = [rng.uniform(west, east), rng.uniform(south, north)]
    low, high = BANDS[band]
    body = {"profile": profile, "points": [start], "points_encoded": False, "details": DETAILS}
    if spin:
        body.update({"algorithm": "round_trip", "round_trip.distance": rng.randint(low, high) * 1000,
                     "round_trip.seed": rng.randint(0, 10**6), "ch.disable": True})
    else:
        km, heading = rng.uniform(low, high), rng.uniform(0, 2 * math.pi)
        body["points"].append([
            start[0] + km * math.sin(heading) / (111.32 * math.cos(math.radians(start[1]))),
            start[1] + km * math.cos(heading) / 111.32,
        ])
    if model:
        body.update({"custom_model": model, "ch.disable": True})
    return body


def report(args, routes, errors, found, compared=0, uncompared=0):
    counts = collections.Counter(name for name, *_ in found)
    hit = {name: len({f[3] for f in found if f[0] == name}) for name in counts}
    out = [
        "# Instruction audit",
        "",
        f"Router `{args.router}`, bbox `{args.bbox}`, seed {args.seed}. "
        f"{routes} routes checked, {errors} requests unroutable.",
        *([f"Reference `{args.reference}`: {compared} routes compared, {uncompared} it did not route. "
           "`ref-*` rows are disagreements to look at, not failures."] if args.reference else []),
        "",
        "| invariant | violations | routes |",
        "|---|---|---|",
        *(f"| {name} | {n} | {hit[name]} |" for name, n in counts.most_common()),
        "",
    ]
    for name, _ in counts.most_common():
        out += [f"## {name}", ""]
        for _, detail, where, route, body in [f for f in found if f[0] == name][: args.examples]:
            out += [f"- route {route}: {detail} ([map](https://www.openstreetmap.org/?mlat={where[1]:.6f}"
                    f"&mlon={where[0]:.6f}#map=18/{where[1]:.6f}/{where[0]:.6f}))",
                    f"  - request: `{json.dumps({k: v for k, v in body.items() if k != 'details'})}`"]
        out.append("")
    return "\n".join(out)


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--router", default="http://localhost:7510")
    p.add_argument("--reference", help="a Valhalla on the same extract, to flag large disagreements")
    p.add_argument("--bbox", default="5.80,49.50,6.40,50.10", help="west,south,east,north (default Luxembourg)")
    p.add_argument("--routes", type=int, default=300)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--examples", type=int, default=5, help="examples listed per invariant")
    p.add_argument("--out", type=Path, default=Path(__file__).resolve().parents[1] / "out/audit.md")
    args = p.parse_args()
    bbox = [float(v) for v in args.bbox.split(",")]
    kinds = variants()

    found, errors, done = [], 0, 0
    pending, uncompared = [], 0
    for n in range(args.routes):
        # One generator per route, so route n can be re-run on its own.
        rng = random.Random(f"{args.seed}:{n}")
        label, profile, model = kinds[n % len(kinds)]
        band = ("urban", "urban", "regional", "regional", "long")[n // len(kinds) % 5]
        spin = n // len(kinds) % 7 == 6
        body = build_body(rng, bbox, band, profile, model, spin)
        try:
            path = request(args.router, body)
        except (urllib.error.URLError, TimeoutError):
            errors += 1
            continue
        done += 1
        line = path["points"]["coordinates"]
        route = f"{args.seed}:{n} ({label}, {band}{', spin' if spin else ''})"
        # round_trip places its own vias, so a spin has no expected count.
        problems = check(path, vias=None if spin else 0)
        if profile == "moto" and not spin and motorway_share(path) > 0.2:
            rules = (model or {}).get("priority", []) + [{"if": "road_class == MOTORWAY", "multiply_by": 0}]
            try:
                other = request(args.router, {**body, "ch.disable": True, "custom_model": {"priority": rules}})
                if other["time"] <= 1.2 * path["time"]:
                    problems.append(("moto-motorway", 0, f"{motorway_share(path):.0%} motorway; without it "
                                     f"takes {other['time'] / path['time']:.2f}x the time"))
            except (urllib.error.URLError, TimeoutError):
                pass
        # A spin has no destination to hand the reference.
        if args.reference and not spin:
            try:
                seconds, other_line = reference_route(args.reference, profile, body["points"])
                pending.append((profile, path, seconds, other_line, route, body))
            except (urllib.error.URLError, TimeoutError):
                uncompared += 1
        found += [(name, detail, line[index], route, body) for name, index, detail in problems]

    if not done:
        sys.exit(f"no route came back from {args.router}")
    found += compare(pending)
    text = report(args, done, errors, found, len(pending), uncompared)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(text)
    print(text.split("\n## ")[0])
    print(f"report: {args.out}")


if __name__ == "__main__":
    main()

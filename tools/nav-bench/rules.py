#!/usr/bin/env python3
"""Rules-of-the-road scenarios for GraphHopper (T2, docs/NAVIGATION_TEST_BENCH.md).

Each scenario under testdata/nav/rules/ draws a tiny road network as ASCII art,
tags its ways, and states what a route across it must or must not do. This
script turns every scenario into one .osm file (each scenario in its own grid
cell, so they cannot connect), and checks a running GraphHopper's answers
against the expectations.

    rules.py build <scenario-dir> <out-dir>   -> out-dir/rules.osm, out-dir/queries.json
    rules.py check <queries.json> <gh-url>    -> one PASS/FAIL/KNOWN line per query; exit 1 on any FAIL

Standard library only. run.sh wires the two around a throwaway GraphHopper.

Scenario format (one file per scenario, `# ` starts a comment):

    map:                      ASCII art until the first blank line. Each letter
      a                       a-z/A-Z is a node; every other character is
      |                       decoration. One column is GRID_X metres east, one
    b-c-d                     row GRID_Y metres south (a terminal cell is about
      |                       twice as tall as wide, so angles look right).
      e
    grid: 10 20               optional: metres per column and per row
    way bc highway=secondary name=Main      a way through those nodes, in order
    node c barrier=bollard                  tags on a node
    restriction no_left_turn from=bc via=c to=ca [k=v ...]
                              from/to name a way by its node string; it must
                              start or end at the via node, as OSM requires.
                              via may be a node letter or a way's node string.
    route moto b -> a : <expectation>
    route car  b -> a heading=90 : <expectation>

Expectations, on the route's node sequence (polyline vertices mapped to the
nearest letter) and instructions:

    via "b c d"         the sequence contains these nodes, consecutively
    not via "b c a"     it does not
    exactly "b c d a"   it is exactly this
    refused             GraphHopper finds no route (HTTP 400)
    says "Turn left"    some instruction's text contains this
    signs 0,-2,4        the instruction sign codes are exactly these
    max_speed "b c" 70  the max_speed detail on that stretch is 70 (null: none)

`known "#123"` before an expectation marks an accepted failure, tracked in that
issue: it prints KNOWN and doesn't fail the run. Once it passes, the run fails
until the marker is removed.
"""

from __future__ import annotations

import json
import math
import re
import shlex
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from xml.sax.saxutils import quoteattr

# Where cell 0 sits: open sea west of the Belgian coast, so nothing real is
# nearby and country-dependent defaults are still Belgium's neighbourhood.
ORIGIN_LAT = 51.5
ORIGIN_LON = 2.0
# Cells are this far apart, in degrees: ~11 km north, ~7 km east. No scenario
# is anywhere near that big, so two scenarios can never share a road.
CELL_DEG = 0.1
CELLS_PER_ROW = 20
GRID_X = 10.0
GRID_Y = 20.0
M_PER_DEG_LAT = 111_320.0
# A node further than this from the polyline was not passed.
NODE_MATCH_METERS = 3.0
# The app's request (RoutingClient.routeViaRequest, no preferences).
APP_DETAILS = ("max_speed", "roundabout", "road_class")


# `#` then space or end of line, so `known "#123"` is not a comment.
COMMENT = re.compile(r"(^|\s)#(\s.*|$)")


class ScenarioError(ValueError):
    pass


@dataclass
class Way:
    nodes: str
    tags: dict[str, str]


@dataclass
class Restriction:
    kind: str
    from_way: str
    via: str
    to_way: str
    tags: dict[str, str]


@dataclass
class Query:
    profile: str
    start: str
    end: str
    heading: int | None
    expectation: str
    line: int


@dataclass
class Scenario:
    name: str
    nodes: dict[str, tuple[float, float]]  # letter -> (east m, north m)
    ways: list[Way] = field(default_factory=list)
    node_tags: dict[str, dict[str, str]] = field(default_factory=dict)
    restrictions: list[Restriction] = field(default_factory=list)
    queries: list[Query] = field(default_factory=list)


def _tags(words: list[str], where: str) -> dict[str, str]:
    out = {}
    for w in words:
        if "=" not in w:
            raise ScenarioError(f"{where}: expected key=value, got {w!r}")
        k, v = w.split("=", 1)
        out[k] = v
    return out


def parse(text: str, name: str) -> Scenario:
    lines = text.splitlines()
    grid_x, grid_y = GRID_X, GRID_Y
    art: list[str] = []
    i = 0
    rest: list[tuple[int, str]] = []
    while i < len(lines):
        raw = lines[i]
        stripped = COMMENT.sub("", raw).rstrip() if not raw.lstrip().startswith("#") else ""
        if stripped.strip() == "map:":
            i += 1
            while i < len(lines) and lines[i].strip():
                art.append(lines[i])
                i += 1
            continue
        if stripped.strip():
            rest.append((i + 1, stripped.strip()))
        i += 1
    for _, s in rest:
        if s.startswith("grid:"):
            parts = s.split()[1:]
            grid_x, grid_y = float(parts[0]), float(parts[1])
    if not art:
        raise ScenarioError(f"{name}: no map")
    nodes: dict[str, tuple[float, float]] = {}
    for row, line in enumerate(art):
        for col, ch in enumerate(line):
            if ch.isalpha():
                if ch in nodes:
                    raise ScenarioError(f"{name}: node {ch!r} drawn twice")
                nodes[ch] = (col * grid_x, -row * grid_y)
    sc = Scenario(name=name, nodes=nodes)

    def need(letters: str, where: str) -> None:
        for ch in letters:
            if ch not in nodes:
                raise ScenarioError(f"{where}: node {ch!r} is not on the map")

    for lineno, s in rest:
        where = f"{name}:{lineno}"
        words = shlex.split(s) if not s.startswith("route ") else s.split()
        head = words[0]
        if head == "grid:":
            continue
        if head == "way":
            need(words[1], where)
            if len(words[1]) < 2:
                raise ScenarioError(f"{where}: a way needs two nodes")
            sc.ways.append(Way(words[1], _tags(words[2:], where)))
        elif head == "node":
            need(words[1], where)
            sc.node_tags.setdefault(words[1], {}).update(_tags(words[2:], where))
        elif head == "restriction":
            args = _tags(words[2:], where)
            try:
                r = Restriction(words[1], args.pop("from"), args.pop("via"), args.pop("to"), args)
            except KeyError as e:
                raise ScenarioError(f"{where}: restriction needs {e.args[0]}=") from None
            sc.restrictions.append(r)
        elif head == "route":
            m = re.match(r"route\s+(\w+)\s+(\w)\s*->\s*(\w)((?:\s+\w+=\S+)*)\s*:\s*(.+)$", s)
            if not m:
                raise ScenarioError(f"{where}: can't read route line {s!r}")
            profile, a, b, opts, expect = m.groups()
            need(a + b, where)
            heading = None
            for opt in opts.split():
                k, v = opt.split("=", 1)
                if k != "heading":
                    raise ScenarioError(f"{where}: unknown route option {k!r}")
                heading = int(v)
            _parse_expectation(expect, where)
            sc.queries.append(Query(profile, a, b, heading, expect.strip(), lineno))
        else:
            raise ScenarioError(f"{where}: unknown line {head!r}")
    _validate_restrictions(sc)
    return sc


def _way_by_nodes(sc: Scenario, nodes: str, where: str) -> Way:
    for w in sc.ways:
        if w.nodes == nodes or w.nodes == nodes[::-1]:
            return w
    raise ScenarioError(f"{where}: no way {nodes!r}")


def _validate_restrictions(sc: Scenario) -> None:
    for r in sc.restrictions:
        where = f"{sc.name}: restriction {r.kind}"
        fw = _way_by_nodes(sc, r.from_way, where)
        tw = _way_by_nodes(sc, r.to_way, where)
        if len(r.via) == 1:
            ends_f = (fw.nodes[0], fw.nodes[-1])
            ends_t = (tw.nodes[0], tw.nodes[-1])
            if r.via not in ends_f or r.via not in ends_t:
                raise ScenarioError(f"{where}: from and to must start or end at via {r.via!r} (split the way)")
        else:
            _way_by_nodes(sc, r.via, where)


def _split_known(words: list[str], where: str) -> tuple[str | None, list[str]]:
    if words[:1] != ["known"]:
        return None, words
    if len(words) < 2 or not re.fullmatch(r"#\d+", words[1]):
        raise ScenarioError(f"{where}: write `known \"#123\" <expectation>`")
    return words[1], words[2:]


def _parse_expectation(expect: str, where: str) -> tuple[str, list[str]]:
    _, words = _split_known(shlex.split(expect), where)
    kinds = {"via": 1, "not": 2, "exactly": 1, "refused": 0, "says": 1, "signs": 1, "max_speed": 2}
    if not words or words[0] not in kinds:
        raise ScenarioError(f"{where}: unknown expectation {expect!r}")
    if words[0] == "not" and (len(words) != 3 or words[1] != "via"):
        raise ScenarioError(f"{where}: write `not via \"a b\"`")
    if len(words) - 1 != kinds[words[0]]:
        raise ScenarioError(f"{where}: {words[0]} takes {kinds[words[0]]} argument(s)")
    return words[0], words[1:]


# --- build -------------------------------------------------------------------


def cell_origin(index: int) -> tuple[float, float]:
    return (ORIGIN_LAT + (index // CELLS_PER_ROW) * CELL_DEG, ORIGIN_LON + (index % CELLS_PER_ROW) * CELL_DEG)


def to_latlon(origin: tuple[float, float], east: float, north: float) -> tuple[float, float]:
    lat0, lon0 = origin
    m_per_lon = M_PER_DEG_LAT * math.cos(math.radians(lat0))
    return (round(lat0 + north / M_PER_DEG_LAT, 7), round(lon0 + east / m_per_lon, 7))


def node_id(cell: int, letter: str) -> int:
    return cell * 1000 + ord(letter)


def build(scenarios: list[Scenario]) -> tuple[str, list[dict]]:
    """The .osm document and the queries, with coordinates, for `check`."""
    out = ['<?xml version="1.0" encoding="UTF-8"?>', '<osm version="0.6" generator="detour nav-bench">']
    # OSM files list all nodes, then all ways, then all relations; GraphHopper
    # refuses any other order, so each kind is collected across scenarios.
    ways: list[str] = []
    relations: list[str] = []
    queries = []
    for cell, sc in enumerate(scenarios):
        origin = cell_origin(cell)
        coords = {ch: to_latlon(origin, e, n) for ch, (e, n) in sc.nodes.items()}
        for ch, (lat, lon) in sorted(coords.items()):
            tags = sc.node_tags.get(ch, {})
            attrs = f'id="{node_id(cell, ch)}" version="1" lat="{lat}" lon="{lon}"'
            if tags:
                out.append(f"  <node {attrs}>")
                out += [f"    <tag k={quoteattr(k)} v={quoteattr(v)}/>" for k, v in tags.items()]
                out.append("  </node>")
            else:
                out.append(f"  <node {attrs}/>")
        way_ids = {}
        for k, w in enumerate(sc.ways):
            wid = cell * 1000 + k + 1
            way_ids[w.nodes] = wid
            ways.append(f'  <way id="{wid}" version="1">')
            ways += [f'    <nd ref="{node_id(cell, ch)}"/>' for ch in w.nodes]
            ways += [f"    <tag k={quoteattr(k2)} v={quoteattr(v)}/>" for k2, v in w.tags.items()]
            ways.append("  </way>")

        def wid_of(nodes: str) -> int:
            return way_ids.get(nodes) or way_ids[nodes[::-1]]

        for k, r in enumerate(sc.restrictions):
            rid = cell * 1000 + k + 1
            relations.append(f'  <relation id="{rid}" version="1">')
            relations.append(f'    <member type="way" ref="{wid_of(r.from_way)}" role="from"/>')
            if len(r.via) == 1:
                relations.append(f'    <member type="node" ref="{node_id(cell, r.via)}" role="via"/>')
            else:
                relations.append(f'    <member type="way" ref="{wid_of(r.via)}" role="via"/>')
            relations.append(f'    <member type="way" ref="{wid_of(r.to_way)}" role="to"/>')
            relations.append('    <tag k="type" v="restriction"/>')
            # A restriction:<vehicle> tag replaces the plain one.
            if not any(key.startswith("restriction:") for key in r.tags):
                relations.append(f"    <tag k=\"restriction\" v={quoteattr(r.kind)}/>")
            relations += [f"    <tag k={quoteattr(k2)} v={quoteattr(v)}/>" for k2, v in r.tags.items()]
            relations.append("  </relation>")
        for q in sc.queries:
            queries.append({
                "scenario": sc.name,
                "line": q.line,
                "profile": q.profile,
                "from": coords[q.start],
                "to": coords[q.end],
                "heading": q.heading,
                "expect": q.expectation,
                "nodes": coords,
            })
    out += ways + relations
    out.append("</osm>")
    return "\n".join(out) + "\n", queries


# --- check -------------------------------------------------------------------


def request_url(base: str, q: dict) -> str:
    """The app's no-preferences GET (RoutingClient.routeViaRequest), heading included."""
    params = [("profile", q["profile"])]
    for p in (q["from"], q["to"]):
        params.append(("point", f"{p[0]},{p[1]}"))
    params.append(("points_encoded", "false"))
    params += [("details", d) for d in APP_DETAILS]
    if q.get("heading") is not None:
        params += [("ch.disable", "true"), ("heading", str(q["heading"] % 360)), ("heading_penalty", "300")]
    return base.rstrip("/") + "/route?" + urllib.parse.urlencode(params)


def node_sequence(coordinates: list[list[float]], nodes: dict[str, list[float]]) -> tuple[str, list[float]]:
    """Letters the polyline ([lon, lat] pairs) passes, repeats collapsed, and
    for each the position it was passed at, in polyline indices (2.5: halfway
    between vertex 2 and 3). Segments are matched, not just vertices:
    GraphHopper drops a node on a straight stretch from the polyline."""
    seq, pos = [], []
    for i in range(max(len(coordinates) - 1, 1)):
        a, b = coordinates[i], coordinates[min(i + 1, len(coordinates) - 1)]
        m_lon = M_PER_DEG_LAT * math.cos(math.radians(a[1]))
        bx, by = (b[0] - a[0]) * m_lon, (b[1] - a[1]) * M_PER_DEG_LAT
        length2 = bx * bx + by * by
        passed = []
        for ch, (nlat, nlon) in nodes.items():
            px, py = (nlon - a[0]) * m_lon, (nlat - a[1]) * M_PER_DEG_LAT
            t = min(1.0, max(0.0, (px * bx + py * by) / length2)) if length2 else 0.0
            if math.hypot(px - t * bx, py - t * by) <= NODE_MATCH_METERS:
                passed.append((t, ch))
        for t, ch in sorted(passed):
            if not seq or seq[-1] != ch:
                seq.append(ch)
                pos.append(i + t)
    return "".join(seq), pos


def judge(expect: str, status: int, body: dict, nodes: dict) -> tuple[bool, str]:
    """Whether a GraphHopper answer meets [expect]; the second value says what was seen."""
    kind, args = _parse_expectation(expect, "check")
    if kind == "refused":
        return status == 400, f"HTTP {status}"
    if status != 200:
        return False, f"HTTP {status}: {body.get('message', '')}"
    path = body["paths"][0]
    seq, idx = node_sequence(path["points"]["coordinates"], nodes)
    spaced = " ".join(seq)
    if kind == "via":
        return args[0].replace(" ", "") in seq, f"route {spaced}"
    if kind == "not":
        return args[1].replace(" ", "") not in seq, f"route {spaced}"
    if kind == "exactly":
        return args[0].replace(" ", "") == seq, f"route {spaced}"
    texts = [ins["text"] for ins in path.get("instructions", [])]
    if kind == "says":
        return any(args[0] in t for t in texts), f"instructions {texts}"
    if kind == "signs":
        want = [int(x) for x in args[0].split(",")]
        got = [ins["sign"] for ins in path.get("instructions", [])]
        return got == want, f"signs {got} {texts}"
    if kind == "max_speed":
        stretch = args[0].replace(" ", "")
        want = None if args[1] == "null" else float(args[1])
        pos = seq.find(stretch)
        if pos < 0:
            return False, f"route {spaced} does not ride {args[0]}"
        lo, hi = idx[pos], idx[pos + len(stretch) - 1]
        seen = [d[2] for d in path.get("details", {}).get("max_speed", []) if d[0] < hi and d[1] > lo]
        return bool(seen) and all(v == want for v in seen), f"max_speed {seen} on {args[0]}"
    raise AssertionError(kind)


def fetch(url: str) -> tuple[int, dict]:
    try:
        with urllib.request.urlopen(url, timeout=30) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.load(e)
        except json.JSONDecodeError:
            return e.code, {}


def check(queries: list[dict], base: str, fetch_fn=fetch) -> int:
    failures = known_failures = 0
    for q in queries:
        status, body = fetch_fn(request_url(base, q))
        ok, seen = judge(q["expect"], status, body, q["nodes"])
        known, _ = _split_known(shlex.split(q["expect"]), "check")
        if known and not ok:
            known_failures += 1
            verdict = "KNOWN"
        elif known:
            failures += 1
            verdict = "FAIL"
            seen = f"passes now, drop `known \"{known}\"` ({seen})"
        else:
            failures += not ok
            verdict = "PASS" if ok else "FAIL"
        print(f"{verdict}  {q['scenario']}:{q['line']}  {q['profile']}  {q['expect']}  -- {seen}")
    print(f"\n{len(queries) - failures - known_failures}/{len(queries)} passed, {known_failures} known failures")
    return 1 if failures else 0


def load_dir(directory: Path) -> list[Scenario]:
    files = sorted(directory.glob("*.scenario"))
    if not files:
        raise ScenarioError(f"no *.scenario files in {directory}")
    return [parse(f.read_text(), f.stem) for f in files]


def main(argv: list[str]) -> int:
    if len(argv) == 4 and argv[1] == "build":
        scenarios = load_dir(Path(argv[2]))
        osm, queries = build(scenarios)
        out = Path(argv[3])
        out.mkdir(parents=True, exist_ok=True)
        (out / "rules.osm").write_text(osm)
        (out / "queries.json").write_text(json.dumps(queries, indent=1))
        print(f"{len(scenarios)} scenarios, {len(queries)} queries -> {out}")
        return 0
    if len(argv) == 4 and argv[1] == "check":
        return check(json.loads(Path(argv[2]).read_text()), argv[3])
    print(__doc__)
    return 2


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except ScenarioError as e:
        print(f"error: {e}", file=sys.stderr)
        sys.exit(2)

#!/usr/bin/env python3
"""Replay a route on a device and compare what navigation did with the simulator.

    replay_trace.py <route.txt> [--serial S] [--speedup N] [--surface phone|car]
    replay_trace.py --compare <dir>

T5 of docs/NAVIGATION_TEST_BENCH.md (#1202). The debug build records each
navigation event (`NavTrace`: banner, prompt, "Off route", reroute, arrival).
This script feeds it a route file through the location port, waits for you to
press Start, pulls the record, has the drive simulator ride the same fixes
over the routes the device got, and compares the two: same events, same order,
times within 2 s of drive time. A difference is in the app's delivery, since
the simulator runs the app's own rules.

Exit status: 0 the same, 1 different, 2 the run did not work.
--compare repeats the simulation and comparison on an earlier run's directory.
Standard library only.
"""

import argparse
import json
import math
import os
import re
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
OUT = Path(__file__).resolve().parent / "out"
APP = "io.github.maxke24.detour.debug"
RECEIVER = f"{APP}/com.jellemax.detour.debug.DebugReplayReceiver"
ACTIVITY = f"{APP}/com.jellemax.detour.MainActivity"

INTERVAL_MS = 1000
# Stand at the start for this long at most while the route is fetched and Start pressed.
HOLD_S = 900
# Stand at the end, past NavPolicy.PARKED_ARRIVE_MS, so a stop short of the line's end can arrive.
TAIL_S = 30
ARM_TIMEOUT_S = 40
POLL_S = 2

TIME_TOLERANCE_S = 2
# What 2 s is worth at the fastest a checked-in route goes (54 m/s), plus rounding.
METERS_TOLERANCE = 120

# Further than this is more than the router snapping the start to a road.
START_TOLERANCE_M = 100
METERS_PER_DEGREE = 111_195

# Lines about the run itself, which the simulator does not write.
DEVICE_ONLY = {"start", "route", "fix", "replay", "replay_end", "end"}


class RunFailed(Exception):
    pass


# ---- comparing ------------------------------------------------------------

@dataclass(frozen=True)
class Event:
    t: int
    key: tuple          # what must be equal
    meters: int | None  # what must be close: distance shown, or spoken
    line: str


SPOKEN_DISTANCE = re.compile(r'^"In (\d+) (kilometers?|meters), ')


def parse_event(line):
    fields = line.split("\t")
    t, kind = int(fields[0].removeprefix("t=")), fields[1]
    meters, key = None, (kind,)
    if kind == "banner":
        key = (kind, fields[2], fields[3])
        meters = int(next(f for f in fields if f.startswith("in="))[3:-1])
    elif kind == "speak":
        said = fields[2]
        distance = SPOKEN_DISTANCE.match(said)
        if distance:
            meters = int(distance[1]) * (1 if distance[2] == "meters" else 1000)
            said = '"' + said[distance.end():]
        key = (kind, distance is not None, said)
    elif kind == "reroute":
        key = (kind, next(f for f in fields if f.startswith("ok=")))
        line = "\t".join(fields[:4])  # not the route a device's line ends with
    return Event(t, key, meters, line)


def device_events(text):
    """The events of a device trace, t=0 being the replay's first fix. What
    happened before that, standing at the start, counts as t=0."""
    lines = [line for line in text.splitlines() if line.strip()]
    kinds = [line.split("\t")[1] for line in lines]
    if "replay" not in kinds:
        raise RunFailed("the trace has no replay in it: guidance was not running when the route started")
    began = len(kinds) - 1 - kinds[::-1].index("replay")
    ended = next((i for i in range(began, len(kinds)) if kinds[i] in ("replay_end", "end")), len(kinds))
    events = []
    for i, line in enumerate(lines[:ended]):
        if kinds[i] in DEVICE_ONLY:
            continue
        event = parse_event(line)
        events.append(Event(0, event.key, event.meters, line) if i < began else event)
    return events


def meters_from_start(trace, fixes):
    """How far the device's first route begins from the first replayed fix."""
    route = next(line.split("\t")[2] for line in trace.splitlines() if "\troute\t" in line)
    lat, lon = json.loads(route)["points"][0]
    fix_lon, fix_lat = map(float, fixes.split()[:2])
    east = (lon - fix_lon) * math.cos(math.radians(lat))
    return math.hypot(lat - fix_lat, east) * METERS_PER_DEGREE


def simulated_events(text):
    events = [parse_event(line) for line in text.splitlines() if line.strip()]
    return [Event(max(0, e.t), e.key, e.meters, e.line) for e in events]


def meters_tolerance(a, b):
    # A prompt a kilometre or more out is spoken to the nearest kilometre.
    return 1000 if max(a.meters, b.meters) >= 1000 and a.key[0] == "speak" else METERS_TOLERANCE


def same(a, b):
    if a.key != b.key or abs(a.t - b.t) > TIME_TOLERANCE_S:
        return False
    return a.meters is None or abs(a.meters - b.meters) <= meters_tolerance(a, b)


def align(simulated, device):
    """The longest in-order pairing of same() events, as (simulated, device)
    pairs with None where one side has nothing."""
    n, m = len(simulated), len(device)
    best = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n - 1, -1, -1):
        for j in range(m - 1, -1, -1):
            best[i][j] = max(best[i + 1][j], best[i][j + 1])
            if same(simulated[i], device[j]):
                best[i][j] = max(best[i][j], 1 + best[i + 1][j + 1])
    pairs, i, j = [], 0, 0
    while i < n or j < m:
        if i < n and j < m and same(simulated[i], device[j]) and best[i][j] == 1 + best[i + 1][j + 1]:
            pairs.append((simulated[i], device[j]))
            i, j = i + 1, j + 1
        elif j == m or (i < n and best[i + 1][j] >= best[i][j + 1]):
            pairs.append((simulated[i], None))
            i += 1
        else:
            pairs.append((None, device[j]))
            j += 1
    return pairs


def report(simulated, device):
    """(number of differences, the diff as text)."""
    out, differences = ["--- simulated", "+++ device"], 0
    for want, got in align(simulated, device):
        if want and got:
            out.append(f"  {got.line}")
        else:
            differences += 1
            out.append(f"- {want.line}" if want else f"+ {got.line}")
    return differences, "\n".join(out)


# ---- simulating -----------------------------------------------------------

def simulate(directory):
    (directory / "simulated.txt").unlink(missing_ok=True)
    run = subprocess.run(
        [str(REPO / "gradlew"), "-q", ":app:testDebugUnitTest", "--rerun",
         "--tests", "com.jellemax.detour.map.drivesim.DeviceTraceSimulation"],
        cwd=REPO, env={**os.environ, "DETOUR_NAV_TRACE": str(directory.resolve())})
    if run.returncode != 0 or not (directory / "simulated.txt").exists():
        raise RunFailed("the simulation failed; see Gradle's output above")


def compare(directory):
    device_text = (directory / "device.txt").read_text()
    device = device_events(device_text)  # before Gradle: a useless trace fails at once
    simulate(directory)
    differences, text = report(simulated_events((directory / "simulated.txt").read_text()), device)
    (directory / "diff.txt").write_text(text + "\n")
    print(text)
    away = meters_from_start(device_text, (directory / "fixes.txt").read_text())
    if away > START_TOLERANCE_M:
        print(f"\nWARNING: guidance started {away:.0f} m from the replay's first fix. "
              "Differences before the first reroute may come from that; record again.")
    print(f"\n{differences} difference(s) in {len(device)} device events; kept in {directory}")
    return 1 if differences else 0


# ---- the device -----------------------------------------------------------

class Device:
    def __init__(self, serial):
        self.adb = ["adb"] + (["-s", serial] if serial else [])

    def shell(self, command, data=None):
        done = subprocess.run([*self.adb, "shell", command], input=data, capture_output=True, text=True)
        if done.returncode != 0:
            raise RunFailed(f"adb shell {command}: {(done.stderr or done.stdout).strip()}")
        return done.stdout.replace("\r", "")

    def app(self, command, data=None):
        return self.shell(f"run-as {APP} sh -c '{command}'", data)

    def broadcast(self, extras):
        # 0x20: also to an app that was force-stopped or never opened.
        return self.shell(f"am broadcast -f 0x20 -n {RECEIVER} {extras}")

    def push(self, name, points):
        self.app(f"cat > files/{name}", "".join(f"{point}\n" for point in points))
        if int(self.app(f"wc -l < files/{name}")) != len(points):
            raise RunFailed(f"{name} did not arrive whole")

    def arm(self, name, speedup):
        """Start replaying [name], once the tracking service is there to do it."""
        deadline = time.monotonic() + ARM_TIMEOUT_S
        extras = f"--es port_route {name} --el interval_ms {INTERVAL_MS} --ei speedup {speedup}"
        while '"armed"' not in self.broadcast(extras):
            if time.monotonic() > deadline:
                raise RunFailed("the replay did not start: is the debug build from this branch installed, "
                                "open on the map, and allowed precise location?")
            time.sleep(1)

    def disarm(self):
        self.broadcast("--es port_route ''")

    def trace(self, name):
        return self.app(f"cat files/{name} 2>/dev/null || true")


def kinds_in(trace):
    return [line.split("\t")[1] for line in trace.splitlines() if "\t" in line]


def wait_for(device, name, wanted, timeout_s):
    """The trace, once it holds one of the [wanted] events."""
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        trace = device.trace(name)
        if wanted & set(kinds_in(trace)):
            return trace
        time.sleep(POLL_S)
    raise RunFailed(f"no {' or '.join(sorted(wanted))} in the trace after {timeout_s:.0f} s")


def read_route(path):
    points = []
    for line in Path(path).read_text().splitlines():
        parts = re.split(r"[ ,\t]+", line.strip())
        try:
            float(parts[0]), float(parts[1])
        except (IndexError, ValueError):
            continue  # the app skips unreadable lines the same way
        points.append(f"{parts[0]} {parts[1]}")
    if len(points) < 2:
        raise RunFailed(f"{path}: need at least 2 points")
    return points


def record(device, points, surface, speedup):
    """Replay [points] with guidance running; returns the device's trace."""
    name = f"nav-trace-{surface}.txt"
    device.push("nav-hold.txt", points[:1] * HOLD_S)
    device.push("nav-route.txt", points)
    device.shell(f"am start -n {ACTIVITY}")
    try:
        device.arm("nav-hold.txt", 1)
        if surface == "phone":
            # Only now set the destination, so the app routes from the route's start
            # and not from wherever it last was.
            time.sleep(POLL_S)
            lon, lat = points[-1].split()
            device.broadcast(f"--es nav_to {lat},{lon}")
            # NEW_TASK | CLEAR_TASK: a new MapScreen, which opens with that destination.
            device.shell(f"am start -f 0x10008000 -n {ACTIVITY}")
            # Closing the old one can stop the tracking service, and the hold with it.
            time.sleep(POLL_S)
            device.arm("nav-hold.txt", 1)
        device.app(f"rm -f files/{name}")
        print(f"The {surface} is standing at the route's start. "
              + ("Press Start on the phone" if surface == "phone" else "Start navigation on the head unit")
              + f" (within {HOLD_S // 60} min).", flush=True)
        wait_for(device, name, {"banner"}, HOLD_S - ARM_TIMEOUT_S)
        time.sleep(POLL_S)  # let the first prompt out before the rider moves
        device.arm("nav-route.txt", speedup)
        wall = len(points) * INTERVAL_MS / 1000 / speedup
        print(f"Guidance is on; replaying {len(points)} fixes at {speedup}x, about {wall / 60:.0f} min. "
              "Keep the app on screen.", flush=True)
        time.sleep(POLL_S)
        # 'replay_end' is also written when the hold gives way to the route.
        deadline = time.monotonic() + wall * 1.5 + 60
        while time.monotonic() < deadline:
            trace = device.trace(name)
            kinds = kinds_in(trace)
            if "replay" in kinds and {"replay_end", "end"} & set(kinds[kinds.index("replay"):]):
                return trace
            time.sleep(POLL_S)
        raise RunFailed("the replay did not finish in time")
    finally:
        device.disarm()


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("route", nargs="?", help="replay route file, `lon lat` a line")
    parser.add_argument("--serial", help="adb serial, when more than one device is attached")
    parser.add_argument("--speedup", type=int, default=5, choices=range(1, 51), metavar="1-50")
    parser.add_argument("--surface", choices=("phone", "car"), default="phone")
    parser.add_argument("--compare", type=Path, metavar="DIR", help="only compare an earlier run")
    args = parser.parse_args(argv)
    if (args.route is None) == (args.compare is None):
        parser.error("give a route file, or --compare DIR")
    try:
        if args.compare:
            return compare(args.compare)
        points = read_route(args.route)
        points += points[-1:] * TAIL_S
        directory = OUT / f"{Path(args.route).stem}-{args.surface}"
        directory.mkdir(parents=True, exist_ok=True)
        trace = record(Device(args.serial), points, args.surface, args.speedup)
        (directory / "device.txt").write_text(trace)
        (directory / "fixes.txt").write_text("".join(f"{p}\n" for p in points))
        return compare(directory)
    except (RunFailed, OSError) as e:
        print(f"replay_trace: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

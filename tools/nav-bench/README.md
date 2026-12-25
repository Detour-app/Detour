# Navigation test bench tools

Tooling for [`docs/NAVIGATION_TEST_BENCH.md`](../../docs/NAVIGATION_TEST_BENCH.md).
What each tier checks, and why, is there; this is how to run the parts that live
here.

| File | Tier | What it does |
| --- | --- | --- |
| `rules.py` | T2 | Turns the scenarios in [`testdata/nav/rules/`](../../testdata/nav/rules/) into one `.osm` and checks a GraphHopper's answers against them |
| `run.sh`, `compose.yml` | T2 | Starts a throwaway GraphHopper on that `.osm` with the repo's dev config, runs the check, stops it |
| `record-golden.sh` | T1 | Records a GraphHopper route with the app's request into [`testdata/nav/golden/`](../../testdata/nav/golden/), with a sidecar naming the router and extract |
| `noisify.py` | T5 | Adds GPS error to a replay route, so a device replay sees the scatter a receiver produces |
| `replay_trace.py` | T5 | Replays a route on a device with guidance on, and compares what the app showed and said with the simulator |
| `test_*.py` | | Offline tests for the above; no router needed |

The headless drive simulation (T4) is Kotlin, in
`app/src/test/java/com/jellemax/detour/map/drivesim/`, and runs with the app's
unit tests.

## Rules of the road (T2)

```sh
tools/nav-bench/run.sh          # exit 0 when every expectation holds
tools/nav-bench/run.sh --keep   # leave GraphHopper up on 127.0.0.1:7520
python3 -m unittest discover -s tools/nav-bench   # offline tests
```

Needs Docker and Python 3. The graph has a few hundred nodes and builds in
seconds, in memory, every run. The image is whatever
`docker/dev/services/graphhopper.yml` pins, and the config is
`docker/dev/config/graphhopper/config.yml` with only `datareader.file` changed and
subnetwork removal turned off (each scenario is a tiny island),
so a failure here is a failure of the config self-hosters run.

Before the import, `run.sh` runs `docker/prod/scripts/resolve_maxspeed.py` over
the generated extract, in a throwaway `python:3.12` container that installs the
script's pinned requirements. The self-host import does not run it yet (#1233).

Each line of output is one expectation:

```
PASS  oneway:13  car  not via "c b a"  -- route c e d a
FAIL  motorcycle-no:12  moto  exactly "a c d b"  -- route a x b
```

### Writing a scenario

One file per rule, `testdata/nav/rules/<rule>.scenario`. The format is in
`rules.py`'s docstring. In short: an ASCII map in which letters are nodes,
`way`/`node`/`restriction` lines that tag it, and `route` lines that state what
a route must do:

```
map:
    a---f
    |   |
b---c---d

way bc highway=secondary name=Main
way cd highway=secondary name=Main
way ca highway=secondary name=North
way af highway=residential
way fd highway=residential
restriction no_left_turn from=bc via=c to=ca

route moto b -> a : not via "b c a"
```

- Write the expectation as the **law** has it, not as GraphHopper does it
  today. A scenario that fails is a finding: fix the config, or record the
  rule as a known limit. Either way the scenario stays.
- A known limit is written `route … : known "#123" <expectation>`, naming its
  issue. It prints `KNOWN` and doesn't fail the run; once it passes, the run
  fails until the marker is removed.
- Split ways at a restriction's via node: OSM requires it, and `rules.py`
  refuses a restriction whose from or to way runs through its via.
- Give the legal alternative a sensible length. A detour ten times longer than
  the banned road tests the penalty, not the ban.
- Requests are the app's no-preferences request (`routeViaRequest`). Avoid
  options (tolls, ferries, unpaved) and curvy presets need the app's custom
  model, which only a Kotlin runner can build faithfully; that runner is not
  written yet.

## Golden routes (T1)

```sh
GH_URL=http://localhost:7510 tools/nav-bench/record-golden.sh roundabouts-esch-differdange 49.50319,5.97335 49.52875,5.89161 moto
tools/nav-bench/record-golden.sh --via 49.85601,6.13583 uturn-at-stop-ettelbruck 49.84767,6.10637 49.74861,6.10418
DETOUR_GOLDEN_UPDATE=1 ./gradlew :app:testDebugUnitTest --tests '*GoldenRouteTest*'
```

The script saves the response byte for byte and writes `<case>.meta.json`:
GraphHopper version, `import_date` and `data_date` from `/info` (a `.pbf`
without a timestamp reports 1970 there, so `import_date` is the one to read),
`GOLDEN_EXTRACT`, the points and the request. `GoldenRouteTest` then rides every
case and compares with `<case>.expected.txt`; `DETOUR_GOLDEN_UPDATE=1` rewrites
them. Re-record all cases together when GraphHopper or the extract changes, and
review the transcript diff. Put points on public roads or squares, never at a
home: the files are public.

The current set was recorded on GraphHopper 12.0 with a Benelux graph, all in
Luxembourg so the dev rig's extract can reproduce them.

## Noisy replay routes (T5)

```sh
tools/nav-bench/noisify.py tools/mocklocation/routes/public-stop-start.txt /tmp/noisy.txt --model urban --seed 6
```

`--model` is `good`, `open-sky` or `urban`, the same numbers as
`GpsErrorModel` in the simulator, and `--seed` reproduces a run. Replay the
result with the `detour-gps-replay` skill. On a device, `MockService` derives
course from position, so course is as noisy as position. That makes heading
rules harsher than in the field, and leaves prompt timing and the snap as they
would be.

## Device replay against the simulator (T5)

```sh
./gradlew :app:assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
tools/nav-bench/replay_trace.py tools/mocklocation/routes/public-stop-start.txt --serial <serial>
tools/nav-bench/noisify.py tools/mocklocation/routes/public-stop-start.txt /tmp/public-stop-start-noisy.txt --model open-sky --seed 1
tools/nav-bench/replay_trace.py /tmp/public-stop-start-noisy.txt --serial <serial>
```

Needs the debug build, a routing server the phone can reach, and precise
location allowed. No mock-location app: fixes go in through the location port.

**Getting the app navigating to the route's end.** The script does all of it
except one tap:

1. It sets the route's last point as the destination (`nav_to` on
   `DebugReplayReceiver`) and reopens the app, so the map comes up with the
   navigation dock for "Replay end".
2. It holds the rider at the route's first point and prints "Press Start on the
   phone". Press **Start** in the dock. The hold lasts 15 minutes, so
   the route is fetched from the right place however long that takes.
3. Once the trace shows guidance running, it starts the route by itself, plus
   30 s stood at the end so a parked arrival can happen.

Before pressing Start: voice guidance on in Settings, and not in a convoy
(both silence the prompts, which then count as missing). Until it finishes,
keep the screen on and the app on the map: the phone's navigation loop stops
in the background. The trip is recorded on the signed-in account like any other.

`--speedup` defaults to 5 (50 minutes of route in 10). The 2 s tolerance is
drive time, so 400 ms of wall time at 5x; rerun a doubtful difference at
`--speedup 1` before calling it a bug. The replay keeps to the route's time at
any factor, and the trace holds the drive clock at each fix (`fix` lines, not in
logcat), which the simulator times cooldowns and dwells on.

`--surface car` records Android Auto instead. The script holds the rider at the
start and waits for you to start navigation on the head unit; no destination is
set there. Any destination works, since the trace says which one it was, but
only one at the route's end arrives.

**Reading the result.** `out/<route>-<surface>/` keeps `device.txt`,
`fixes.txt`, `simulated.txt` and `diff.txt`. In the diff, `-` is an event only
the simulator has and `+` one only the device has; an event more than 2 s off
shows as both. Exit status is 0 for the same, 1 for different, 2 when the run
itself failed. `replay_trace.py --compare <dir>` repeats the simulation and the
comparison without a device.

The simulator rides the routes the device got, including each reroute's answer
and how long it took, so the router is not under test. The answer is on the
`reroute` line as the app received it (`same` for the route it already showed),
so a new route that never reaches the screen is a difference. The simulator also follows the trace
on whether a new route was first read against the fix in hand or the next one,
which at 5x is down to which came first within a frame. It does the same for a
fix that beat the answer by less than a second. A warning that guidance started
away from the replay's first fix means the hold was not running when Start was
pressed: record again. `device.txt` holds those
routes, so don't post it for a personal drive; `diff.txt` still names streets.

The app writes the trace on every navigation in a debug build:
`adb logcat -s DetourNavTrace` to watch, `files/nav-trace-phone.txt` and
`files/nav-trace-car.txt` for the last session of each surface. A `speak` line
means the speech engine took the prompt. A `banner` line is what the navigation
loop handed to the screen, not a reading of the pixels.

## Instruction audit (T3)

```sh
tools/dev-rig/up.sh                      # GraphHopper on Luxembourg, port 7510
tools/nav-bench/audit/audit.py           # 300 seeded routes -> tools/nav-bench/out/audit.md
python3 tools/nav-bench/audit/test_audit.py
```

`--router`, `--bbox`, `--seed`, `--routes` change the target and the sample.
Route `<seed>:<n>` in the report is reproducible, and each example lists its
request. Random points outside the extract are counted as unroutable.

A hit is a lead, not a verdict: read the junction before filing it.
`sign-side` and `sign-flat` need the turn to disagree both at the vertex (what
GraphHopper measures) and over 15 m. `speed-coverage` mostly means the roads
carry no `maxspeed` tag, not that an instruction is wrong. The
junction, roundabout-exit and street-name checks use GraphHopper's own path
details, so they do not test the graph against OSM.

`--reference <url>` also routes each non-spin pair on a Valhalla (`motorcycle`
costing for `moto`, `auto` for `car`). The two assume different speeds, so
times are compared with the run's median ratio per profile: `ref-time` is a
route more than 1.5x off that ratio, `ref-path` one over 1 km apart where the
reference is the faster of the two after the same correction. Build
it from the same `.pbf` as the GraphHopper, or the map differences show up as
router differences:

```sh
mkdir -p valhalla && cp <extract>.osm.pbf valhalla/
docker run --rm -p 127.0.0.1:8002:8002 -v "$PWD/valhalla:/custom_files" ghcr.io/valhalla/valhalla-scripted:latest
tools/nav-bench/audit/audit.py --reference http://localhost:8002
```

**When to run it (owner decision, #1204):** by hand, on the Belgium extract,
after a router config change (`graphhopper/` config, `moto.json`, custom
models) or a GraphHopper or Valhalla version bump. There is no nightly or
weekly schedule: the config rarely changes and a report nobody reads is noise.
Point the audit at a GraphHopper and a Valhalla built from the same Belgium
`.pbf` and pass the Belgium box:

```sh
tools/nav-bench/audit/audit.py --router <belgium-graphhopper-url> \
  --reference <belgium-valhalla-url> --bbox 2.50,49.45,6.45,51.55
```

Compare the counts with the previous run's report; a step up in an invariant
is what to look into. File a bug for each hit that is a real wrong
instruction, with its `<seed>:<n>` route.

Not built yet: road-name checks against OSM and a check of whether the
reference refuses a manoeuvre.

# Navigation test bench

How to check that turn-by-turn navigation is *right*: the route obeys the rules
of the road, the instructions describe the road the rider actually meets, and
the prompts, reroutes and arrival happen at the right moment. This is a design
and a research write-up. It records what exists today, what is missing, and the
order to build the missing parts in.

**Status.** T4 (drive simulation), T1 (golden routes) and the T2 tooling are
built; see "Built so far" below. T5's transcript and its comparison are built,
and have run on a phone: the differences were the bench's own, plus one prompt
said twice (#1265, fixed). Its glyph parity check is still to do (#1202).
T3 is still to do, and T2 has not yet
been run against a GraphHopper. Tracking issue: #1198 (T2 run #1201, T5 #1202,
T1 #1203, T3 #1204).

## What "navigation is correct" means

Navigation is a pipeline, and each stage can be wrong in its own way. A test
bench that only replays a drive and watches the screen mixes these up. The bench
separates them, so a failure points at one stage:

| # | Stage | Lives in | Wrong looks like |
|---|---|---|---|
| 1 | **Map data** | the OSM extract (`docker/*/data`) | a oneway missing, a turn restriction mis-tagged, a road closed in reality |
| 2 | **Router configuration** | `docker/{dev,prod}/config/graphhopper/config.yml`, `moto.json` | a legal road refused, an illegal one allowed, a motorway taken on a bike |
| 3 | **Request building** | `routeViaRequest`, `roundTripQuery`, `snapQuery` (`shared/…/data/RoutingClient.kt`) | a preference not sent, a heading hint ignored, CH left on where it must be off |
| 4 | **Response parsing** | `RoutingClient.parseRoute` | an index off by one, a roundabout exit pointing the wrong way, speed limits on the wrong span |
| 5 | **Route following** | `NavEngine.progress` / `advance` | the snap jumps to the return leg, the distance to the turn is wrong, the ETA drifts |
| 6 | **Decisions** | `NavPolicy` (`app/…/map/NavPolicy.kt`) | a false reroute on GPS noise, a missed reroute after a wrong turn, early or late arrival |
| 7 | **Words and glyphs** | `NavAnnouncer` (shared), four sign→glyph tables (divergence register entry 4) | a prompt too late to act on, the wrong arrow, "turn left" on a fork that is a keep-left |
| 8 | **Delivery** | phone `MapScreen`/`MapNavigation`, Android Auto `car/NavScreen`, BLE display, TTS | the right decision shown wrong, or not shown |

Stages 1–2 answer "does it follow the rules of the road". Stages 4 and 7 answer
"are the descriptions accurate". Stages 5–6 answer "does it behave well while
riding". Stage 8 is the only one that needs a device.

## Today

What already exists and should be reused rather than rebuilt:

- **Pure unit tests** for stages 4–7: `ParsingTest`, `NavStateTest`,
  `ViaStopsTest`, `NavAnnouncerTest` (`shared/src/commonTest`), `NavPolicyTest`
  and `CarManeuverTest` (`app/src/test`). Stages 5–7 are pure functions or
  clockless classes (`NavAnnouncer`'s KDoc: "no clock"; `NavPolicy` takes
  `nowMs`). That is what makes a headless bench possible.
- **Request parity fixtures**: `testdata/web-parity/routing/` pins what
  `routeViaRequest` sends for given preferences (stage 3), checked on both the
  Kotlin and web sides.
- **A local router**: `tools/dev-rig/up.sh` builds GraphHopper on Luxembourg
  with the repo's own `config.yml` and smoke-tests a `car` and a `moto` route.
- **Drive replay into a real device**: `tools/mocklocation` plus the
  `detour-gps-replay` skill (location port, lossless to 50x, or the platform
  mock provider), with recorded baselines in `tools/mocklocation/baseline/`.

What did **not** exist before this bench:

- Any test that runs a real router against known road rules. Nothing checks that
  `config.yml` + `moto.json` refuse an illegal manoeuvre.
- Any check of the instructions against the geometry they describe.
- A headless drive simulation: stages 5–7 are only tested one function at a
  time, never as a session over a whole route with realistic GPS.
- A record of what navigation *said* during a replay, so two builds can be
  compared by more than watching.

## Built so far

| Tier | Where | Runs |
|---|---|---|
| T4 drive simulation | `app/src/test/java/com/jellemax/detour/map/drivesim/` | with the app's unit tests; 13 scenarios in about 2 s, plus the golden routes with GPS noise |
| T1 golden routes | `testdata/nav/golden/` (8 GraphHopper 12 routes in Luxembourg), `GoldenRouteTest` in the same package, `tools/nav-bench/record-golden.sh` | with the app's unit tests, under 1 s |
| T2 scenarios | `testdata/nav/rules/*.scenario` (20 rules, 52 expectations) | `tools/nav-bench/run.sh`, needs Docker |
| T2 tooling | `tools/nav-bench/rules.py`, `run.sh`, `compose.yml` | offline tests: `python3 -m unittest discover -s tools/nav-bench` |
| T5 noisy replay | `tools/nav-bench/noisify.py` | feeds the existing replay rig |
| T5 device transcript | `NavTrace` (debug build), `tools/nav-bench/replay_trace.py` | by hand, needs a phone; see `tools/nav-bench/README.md` |

### What the simulator measured

Each figure is over 200 seeded drives. A "late prompt" is one about a turn
the rider has already passed, or one said again after that turn's at-the-turn
prompt.

| GPS model (`GpsErrorModel`) | Town route: drives with a late prompt | Town route: false reroutes | Out-and-back: "Arrive" announced on the way out | Out-and-back: "Off route" shown |
|---|---|---|---|---|
| `PERFECT` | 0 | 0 | 0 | 0 |
| `GOOD` (σ 2 m, bias 2 m) | 1 | 0 | 10 | 0 |
| `OPEN_SKY` (σ 3 m, bias 3 m) | 15 | 0 | 26 | 0 |
| `URBAN` (σ 6 m, bias 8 m, 3 % multipath) | 81 | 8 | 87 | 20 |

- **Late prompts** come from the global snap flipping between the roads either
  side of a corner. `NavAnnouncer` restarts its once-per-phase latch on every
  change of instruction, so the flip back re-speaks "Turn right onto …" after
  the turn. `DriveSimulationTest.withATypicalPhoneNoTurnIsAnnouncedAfterItIsPassed`
  is the regression test, `@Ignore`d until the fix (#1199).
- **Out-and-back** A→B lines without planned stops were placed by the global
  snap, which on the way out is as near the return leg. Fixed in #1200: the
  phone places the rider forward only on every line, as the car already did.
  After the fix, "Arrive" on the way out is 0 / 0 / 0 / 6 of 200 (perfect,
  good, open sky, urban) and "Off route" is unchanged at 0 / 0 / 0 / 20: the
  heading check already read the forward ride (#1009), so those come from the
  forward snap itself, which in urban multipath can take a jump backwards as
  a U-turn onto the return leg (#1084's rule). The test is
  `anOutAndBackRouteNeverAnnouncesTheReturnLegOnTheWayOut`, on open sky.
- **Reroute distances**: a wrong turn at 50 km/h is rerouted 18 m past the
  junction (median; 29 m at worst). A missed motorway exit at 120 km/h is
  caught about 300 m past the gore (about 9 s; 399 m at worst in town noise). A
  10° slip road stays inside both the 60° heading check and the 60 m distance
  bound until then. That is a design trade-off, recorded here as a baseline,
  not a defect.
- An earlier run with a rider who turned corners as sharp vertices showed
  false reroutes at every corner. They came from the model, not the app: once
  the rider rounds corners (`SimPath.rounded`), they are gone. The lesson for
  the next scenario: the model is part of the test, and a finding is checked
  against it before it becomes an issue.

## The bench in five tiers

Cheapest and most deterministic first. Each tier catches what the one before
cannot.

```
 T1 golden responses ─┐   no server, every PR, milliseconds
 T2 rules of the road ├─► tiny synthetic OSM → real GraphHopper, seconds
 T3 instruction audit ┤   real extract, invariants + reference router, by hand
 T4 drive simulation  ┤   headless closed loop with a GPS noise model, every PR
 T5 device replay     ┘   existing replay rig + transcript capture, before release
```

### T1 — Golden routes (stages 4, 5, 7; no server)

Record real GraphHopper responses once and check them in. A test then runs
the whole shared pipeline over each one, with no network:

1. `parseRoute(json)` → `RouteResult`.
2. Walk a synthetic rider along the polyline at the router's own speed (from
   each instruction's `timeMs`), one fix per second, no noise.
3. Feed every fix to `NavEngine.advance`/`progress` and one `NavAnnouncer`.
4. Write a **transcript**: one line per event — time, distance along, banner
   instruction, glyph sign, distance shown, spoken text, then-pill.
5. Compare to a checked-in `*.expected.txt`.

A transcript reads like this, and a diff of it is reviewable by someone who has
never opened `NavAnnouncer`:

```
t=0     d=0      speak  "In 2 kilometers, Turn right onto Rue de Luxembourg"
t=71    d=1189   speak  "In 400 meters, Turn right onto Rue de Luxembourg"
t=96    d=1477   speak  "Turn right onto Rue de Luxembourg"
t=97    d=1492   banner sign=6 exit=2 "At roundabout, take exit 2 onto N7"
...
t=812   d=11380  arrive
```

Where: `testdata/nav/golden/<case>.response.json` + `<case>.meta.json` (router
version, import date, extract, the points asked for) + `<case>.expected.txt`.
The test is `GoldenRouteTest` in `app/src/test/…/map/drivesim/`, not
`shared/src/androidHostTest` as first planned: it rides each route through
`DriveSimulator`, the same per-fix loop T4 uses, so arrival and reroute
(`NavPolicy`, app-internal) are in the transcript too, and there is one copy
of that loop. `RoutingClient.parseRoute` is public for it. The rider follows the
polyline exactly, with no noise, at each instruction's `distance / time`.
Re-recording is `tools/nav-bench/record-golden.sh` against the dev-rig router
(or any GraphHopper, `GH_URL`); the transcripts are then regenerated with
`DETOUR_GOLDEN_UPDATE=1` and reviewed as a diff. The banner lines (`sign`,
`exit`, distance shown) are where a parse or snap change shows; the `speak`
lines are `NavAnnouncer`'s.

Via stops ride as a plain A→B line: the simulator does not mirror the phone's
planned-stop handling, so a via is announced with GraphHopper's own
"Waypoint 1" text here.

Pick cases for coverage, not volume: a roundabout with each exit number, a
motorway exit, a keep-left fork, a U-turn-at-destination, a via stop, a route
riding the same road out and back (#1084), a route with unknown speed limits.

Catches: parsing regressions, announcer timing changes, `then …` pill logic,
roundabout exit direction. Does not catch: anything the router got wrong — the
response is taken as truth.

### T2 — Rules of the road (stages 1–3; synthetic map, real router)

This is the tier that answers "does it follow the rules of the road", and the
technique is borrowed from the routing engines themselves: OSRM's cucumber
features and Valhalla's *gurka* tests both describe a tiny road network as
ASCII art, build a graph from it, and assert on the route.

GraphHopper reads `.osm` XML as well as `.pbf`, and a graph of a few hundred
nodes builds in seconds. So:

1. Each scenario is a small file: an ASCII map, the ways and their tags, the
   relations, one or more queries, and the expectation.
2. A generator turns all scenarios into **one** `.osm` file, each scenario
   offset to its own grid cell (well apart, e.g. 0.1° per cell) so they cannot
   connect, and node letters become coordinates at a fixed spacing (say 20 m).
3. GraphHopper is started on that file with the repo's **unchanged**
   `config.yml` and `moto.json` (only `datareader.file` swapped, the same trick
   `tools/dev-rig` uses). One graph build per run.
4. The runner sends each query **through `routeViaRequest`**, not a hand-made
   URL, so stage 3 is inside the test, then parses with `parseRoute`.
5. It asserts on the node sequence (polyline vertices mapped back to letters),
   on refusal (`NoRouteException`), or on the instructions.

A scenario:

```
# no-left-turn.scenario
  a
  |
b-c-d
  |
  e

ways:   bcd  highway=secondary name=Main
        ace  highway=secondary name=Cross
relation type=restriction restriction=no_left_turn from=bc via=c to=ca

route moto b -> a : not via "b c a"
route moto b -> a : via "b c d … a" or refused
route car  b -> a : not via "b c a"
```

The scenario catalogue to start with — each row is a rule the router must
honour, for both profiles unless stated:

| Group | Scenarios |
|---|---|
| Direction | `oneway=yes`, `oneway=-1`, implicit oneway on `junction=roundabout`, `oneway=yes` + `oneway:motorcycle=no` |
| Turn restrictions | `no_left_turn`, `no_right_turn`, `no_u_turn`, `only_straight_on`, via-**way** restriction, `except=motorcar`, `restriction:motorcycle=*` |
| Access | `access=no`, `motor_vehicle=no`, `motorcar=no` + `motorcycle=yes`, `motorcycle=no`, `access=private`, `access=destination` (allowed only as first/last leg), `barrier=bollard` / `gate` on a node, `highway=construction` |
| Conditional | `motor_vehicle:conditional=no @ (Nov–Mar)` seasonal closure, a time-of-day one |
| Road type | moto avoids motorway where a parallel road exists (`moto.json` 0.3), refuses `track` when the rider set unpaved off, `toll=yes` / `route=ferry` with the avoid options set and unset |
| Snapping | random-spin destination never on motorway, `motorway_link`, trunk (moto), tunnel or ferry (`snapQuery`) |
| Reroute | heading hint at 30 m/s on a dual carriageway does not open with a U-turn (`HeadingHint`, `rerouteHeadingPenaltySec`) |
| Speed | `maxspeed` on a way appears in `speedLimits` on the right polyline span; `maxspeed=BE:urban` resolves |

**Expect some of these to fail on the current config — that is the point.**
From reading the config, not yet confirmed by a run:

- `moto` is GraphHopper's built-in `car.json` plus priority deltas, so it reads
  `car_access`. Car access in GraphHopper is derived from `motorcar`,
  `motor_vehicle`, `vehicle` and `access`, so `motorcycle=no` is probably
  ignored (a bike routed where it may not go) and `motorcar=no` +
  `motorcycle=yes` probably refused (a legal road lost).
- `turn_costs.vehicle_types: [motorcar, motor_vehicle]` means
  `restriction:motorcycle` and `except=motorcycle` are probably not read for
  `moto`.
- GraphHopper evaluates date-range `:conditional` tags at import, and as far as
  is known ignores time-of-day ones.
- Low-emission zones (Brussels, Antwerp, Ghent) are not a routing concept in
  GraphHopper. Older cars entering one is a rider-facing legal problem for the
  `car` profile.

**Decided (#1212): `moto` keeps car semantics.** Belgium has no
motorcycle-specific road rules, so `moto` follows car access and car turn
restrictions on purpose. The five `known "#1212"` expectations (`motorcycle=no`,
`motorcar=no` + `motorcycle=yes`, `restriction:motorcycle`,
`except=motorcycle`, and no "Continue onto" on a straight name change) are
accepted limits, not bugs; the scenarios stay as regression tests of that
behaviour.

Each other confirmed failure is then a decision: fix it (a custom encoded value or
`moto.json` rule), or record it as a known limit. Either way the scenario stays
as a regression test.

Where: scenarios in `testdata/nav/rules/*.scenario`; generator, checker,
compose file and `run.sh` in `tools/nav-bench/` (built; see its README). The
checker is Python and sends the app's no-preferences request, the same GET
`routeViaRequest` builds. Scenarios that need avoid options or curvy presets
need the app's custom model, which only a Kotlin runner going through the real
`routeViaRequest` can build faithfully: an env-gated test in
`shared/src/androidHostTest`, not written yet. In CI: a job in `compose.yml`
that runs on changes to `docker/*/config/graphhopper/**`, `RoutingClient.kt`,
`RoutePreferences.kt`, `testdata/nav/rules/**` or `tools/nav-bench/**` (and
any other `docker/**` change, the workflow's own filter). The graph build is small
enough not to need caching.

A GraphHopper version bump re-runs this tier. That is the main protection
against an upstream change in how tags are read.

### T3 — Instruction audit on the real map (stages 1, 2, 4, 7; by hand)

Synthetic maps prove the rules; they cannot show that real junctions get
accurate descriptions. T3 runs many real routes and checks them with
**invariants** (no human expectation needed) plus a **reference router**.

**Route generation.** Random origin/destination pairs in the extract, seeded
and logged so a failure can be re-run: short urban (1–5 km), regional
(10–40 km), long (80+ km), `moto` and `car`, each curvy preset, and spins built
the way the app builds them (`roundTrip`, `randomRoadDestination`). A few
hundred routes on Luxembourg cost minutes.

**Invariants per route** — any violation is logged with the route, the index
and a map link:

| Invariant | Why it matters |
|---|---|
| Instruction intervals are contiguous and cover the whole polyline | `NavEngine` looks up the next instruction by index |
| The last instruction is sign 4 (finish); sign 5 appears once per via | arrival and via handling |
| Sum of instruction distances ≈ path distance (±1 %) | remaining distance and ETA |
| The sign agrees with the turn angle measured off the polyline at its start index | the glyph matches the road (GraphHopper's buckets are roughly <0.2 rad continue, <0.8 slight, <1.8 turn, else sharp — read the pinned version's `InstructionsFromEdges` for the real numbers) |
| Every turn instruction starts at a vertex where 3+ OSM ways meet | an instruction in the middle of a road is a phantom |
| A roundabout's `exit_number` equals the exits counted on the ring in OSM between entry and exit, and `roundaboutTurnDeg` has the sign of the exit's side | "take the 3rd exit" must be the 3rd exit |
| A street name in the text matches the OSM `name`/`ref` of the way after the turn | wrong-street prompts |
| No U-turn mid-route unless forced; no turn onto a way whose OSM tags deny access to the profile | rules of the road on real data |
| `moto` motorway share is below a threshold when a non-motorway alternative exists within +20 % time | the profile's intent |
| `speedLimits` covers ≥ N % of the route with a value; no 0 or > 130 km/h in Belgium | speed HUD and ETA |

**Reference router.** Build OSRM or Valhalla on the *same* extract and route
the same pairs. Disagreement is not failure — a motorcycle profile is supposed
to differ — but large disagreements are where bugs hide. Flag for a human:
time ratio > 1.5, a manoeuvre the reference router refuses, a Fréchet distance
over a threshold with a shorter time on the reference. Keep comparison to
self-hosted routers on the same OSM data. Do not scrape Google or similar: their
terms forbid it, and a different map would turn every difference into noise.

**Locale.** `parseRoute` uses GraphHopper's `text` as the spoken cue, and no
request sends `locale`, so instructions are always English. `spokenDistance`
hard-codes "meters"/"kilometers". If Dutch or French prompts are wanted, T3 is
where to check them, per locale, against the same routes.

Output: a markdown report of violation counts per invariant, compared with the
previous run, so a config or version change shows as a step. Run it by hand on
the Belgium extract after a router config change or a GraphHopper/Valhalla
version bump (owner decision, #1204); there is no schedule. Not a CI gate at
first; promote an invariant to a gate once its count is zero.

### T4 — Drive simulation (stages 5–7; headless, closed loop)

The software-in-the-loop tier: run a whole navigation session in a JVM test,
with realistic GPS, and measure behaviour rather than single outputs.

**Loop.** For each route (from T1's golden set, so no server is needed):

```
trajectory generator ──fixes──► NavEngine.advance/progress
                                    │
                                    ▼
                    NavPolicy.decide (reroute, arrive)  ──► NavAnnouncer
                                    │                            │
                     reroute? → next golden route          transcript + metrics
```

**Trajectory generator.** From the polyline and a speed profile (posted limit
or instruction time, with slowing for turns by angle), sample the true position
at 1 Hz, then add a **GPS error model** whose parameters are inputs, never
ambient (§10: time and randomness are arguments):

- white noise, σ 3–8 m;
- slowly varying bias (a first-order Gauss–Markov process, τ ≈ 30 s), which is
  what real receivers drift with;
- multipath jumps: with probability p per fix, an offset of 30–80 m perpendicular
  to the road for 1–3 fixes (urban canyon);
- dropouts (tunnels: 20–60 s with no fixes, then a jump back);
- reported accuracy and course consistent with the error, so
  `OFF_ROUTE_ACCURACY_FACTOR` and the heading check see what they would see in
  the field.

The noise is not limited to synthetic data. A real recorded drive under
`tools/mocklocation/routes/` (or an NMEA log converted the same way) can be
replayed as the trajectory, and the clean polyline then acts as ground truth.

**Scripted rider behaviour**, each a scenario:

- obedient rider, no noise → zero reroutes, every prompt fires once, arrival
  within `ARRIVE_METERS`;
- obedient rider, heavy noise → **zero false reroutes** (the #1008/#1009
  regressions), prompts still in order;
- wrong turn at instruction k → reroute requested within X s and Y m after
  leaving the route, no more than one reroute per episode, the cooldown and
  backoff respected;
- missed motorway exit → the heading check fires before the 60 m distance one;
- out-and-back route → the snap never jumps to the return leg (#1084);
- stop 100 m short of the destination for 20 s → `parkedAtDestination`;
- tunnel dropout → no reroute on the jump back.

**Metrics** per run, checked against limits:

| Metric | Target |
|---|---|
| False reroutes per 100 km (obedient rider) | 0 at σ ≤ 8 m; report at higher |
| Time from leaving route to reroute request | ≤ 5 s at 50 km/h |
| Far/near/now prompt lead time before the turn | ≥ 25 s / 10 s / 3 s at speed (the timed ladder's own constants) |
| Prompts per instruction | exactly one of each due phase, never a repeat |
| Arrival distance from destination | ≤ 40 m |
| ETA error at 25/50/75 % of the route vs simulated truth | report; gate once stable |
| Snap error (snapped vs true position) p95 | report |

Where: `app/src/test/java/com/jellemax/detour/map/drivesim/` (built). It is in
`app` because it needs `NavPolicy`, which is `internal` to `app` until iOS
gets a reroute policy (see its KDoc). `SyntheticRoute`, `SimPath` and
`GpsErrorModel` are pure Kotlin with no Android dependency, so they can move to
`shared/src/commonTest` with `NavPolicy` when that happens. Routes are
synthetic for now (`SyntheticRoute`); once T1's golden routes exist, the same
simulator runs over them. Runs on every PR with the app's unit tests.

This is also the right tier to **tune** the constants: sweep σ and p, plot
false-reroute rate against reroute delay, and pick `OFF_ROUTE_CONFIRM_FIXES`
and `OFF_ROUTE_METERS` from the curve instead of from one drive.

### T5 — Device replay (stage 8; before release)

The existing rig covers delivery. Two additions make it a bench rather than a
demo:

1. **A navigation transcript on the device** (built: `NavTrace` and
   `tools/nav-bench/replay_trace.py`). Log the same events as T1/T4
   (instruction shown, prompt spoken, reroute, arrive) with the drive clock,
   behind the debug build, and pull it after the run like `replay-run.txt`. Then
   a replay of route R on the device must produce the T4 transcript for R,
   within timing tolerance. A difference is a stage 8 bug by construction,
   because stages 5–7 were already checked headless.
2. **Glyph parity.** The same route checked on phone, Android Auto (the Desktop
   Head Unit), and the BLE display: the same sign gives the same arrow. This is
   divergence register entry 4 (four copies of the sign table) turned into a
   check. iOS needs its own run until it has a test target.

Use the location port for transcript comparisons (lossless). Use the mock
provider once per release for the fused-provider leg the port bypasses.

### Field rides

A bench cannot replace riding. It can make rides count: record each test ride,
note every wrong instruction with the time, and turn each confirmed one into a
T2 scenario (if it was a rule) or a T1 golden case plus T3 invariant (if it was
a description). The bench grows from the field instead of from guesses.

## Pass/fail summary

| Tier | Runs | Gate |
|---|---|---|
| T1 golden | every PR, `build.yml` | transcript diff must be reviewed and committed |
| T2 rules | PRs touching routing config/request code, `compose.yml` | every scenario passes or is listed as a known limit |
| T3 audit | by hand, Belgium, after router config or version changes | report only; invariants promoted to gates once at zero |
| T4 simulation | every PR | metric limits above |
| T5 device | before a release, and for stage 8 changes | transcript matches T4; glyph parity |

## Build order

1. **T4** — built: simulator, error model, 13 scenarios (2 pending on bugs).
2. **T2** — built: tooling, 20 scenarios, first run triaged (known failures
   marked), CI job in `compose.yml`.
3. **T1** — built: recorder script, transcript test, 8 golden cases.
4. **T5** — the on-device transcript (built and run on a phone), then glyph parity.
5. **T3** — route generation and invariants, then the reference router.

Layout (✓ = exists):

```
testdata/nav/
  rules/    <name>.scenario                                 ✓ (T2)
  golden/   <case>.response.json, .meta.json, .expected.txt  ✓ (T1, T4)
tools/nav-bench/
  rules.py, run.sh, compose.yml   scenarios → .osm → check  ✓ (T2)
  noisify.py                      GPS error on a replay route ✓ (T5)
  replay_trace.py                 device run vs simulator    ✓ (T5)
  record-golden.sh                router → golden response   ✓ (T1)
  audit/                          route generator, invariants, report (T3)
app/src/test/…/map/drivesim/      simulator, GoldenRouteTest ✓ (T4, T1)
shared/src/androidHostTest/…      Kotlin T2 runner             (T2)
```

## Open questions

- **Instruction language.** English only today (no `locale` sent). Intended or
  not? #1205.
- ~~Which extract for T3?~~ Decided (#1204): Belgium, by hand, after router
  config or version changes. No nightly or weekly schedule.
- **Reference router choice.** OSRM is simpler to run; Valhalla has a
  motorcycle costing (`motorcycle`), which is the closer comparison for `moto`.

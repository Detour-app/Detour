# `car/`: Android Auto

| File | Holds |
| --- | --- |
| `DetourCarAppService.kt`, `DetourCarSession.kt` | entry point, host validation, session |
| `SpinScreen.kt` | first screen: search, spin (road only, car mode), radius; the free-drive map |
| `SearchScreen.kt` | destination search, sharing the phone's recent searches |
| `RoutePreviewScreen.kt` | the route to any destination, Start navigation and Test drive, or why there is no route; pushes `NavScreen` |
| `CarRoutePlan.kt` | that screen's states, failure reasons and start rules, without Android types (tested) |
| `CarLocationAccess.kt` | location permission screen, positions, tracker on/off |
| `NavScreen.kt` | turn-by-turn |
| `CarNavIntent.kt` | "Navigate to X" intent parsing, and the handoff to another nav app |
| `RouteSimulator.kt` | positions along a route for `NavScreen`'s test drive |
| `CarMapRenderer.kt` | the map drawn on the car surface |
| `CarBreakRegroup.kt` | break and regroup actions, pills, banner |

Rules shared with the phone live in `../map/` or `shared/`. Fix a phone/car
duplicate with a shared file under `app/`, not by a trip through `:shared`.

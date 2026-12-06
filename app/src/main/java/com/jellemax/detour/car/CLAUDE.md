# `car/`: Android Auto

| File | Holds |
| --- | --- |
| `DetourCarAppService.kt`, `DetourCarSession.kt` | entry point, host validation, session |
| `SpinScreen.kt` | car "Spin" (road only, car mode); pushes `NavScreen` |
| `SearchScreen.kt` | destination search, sharing the phone's recent searches |
| `NavScreen.kt` | turn-by-turn |
| `CarMapRenderer.kt` | the map drawn on the car surface |
| `CarBreakRegroup.kt` | break and regroup actions, pills, banner |

Rules shared with the phone live in `../map/` or `shared/`. Fix a phone/car
duplicate with a shared file under `app/`, not by a trip through `:shared`.

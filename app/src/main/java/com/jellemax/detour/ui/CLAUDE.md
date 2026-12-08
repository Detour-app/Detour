# `ui/`: Android screens (Compose)

Which package a file belongs to: the `detour-ui-structure` skill. State and effect
traps: `detour-compose-state-hazards`.

## The map screen

`MapScreen.kt` composes it; `MapScreenState.kt` holds its screen-lifetime state.

| Concern | File |
| --- | --- |
| Per-frame camera and position-dot loops; tuning constants | `MapCamera.kt`, `MapCameraTuning.kt` |
| MapLibre view, style, overlays | `MapLibreMap.kt` |
| Turn-by-turn session; route before Start | `MapNavigation.kt`, `MapRoutePreview.kt` |
| Spoken guidance (`NavVoice`, `announceAloud`) | `MapGuidanceVoice.kt` |
| Top rail, bottom slot, speed HUD and push-to-talk | `MapChrome.kt`, `MapBottom.kt`, `MapHud.kt` |
| Camera chime and average-speed section; Overpass prefetch | `MapHazardAlerts.kt`, `MapHazardPrefetch.kt` |
| Convoy gap, break/regroup, circle members | `MapConvoyGap.kt`, `MapBreakRegroup.kt`, `MapCircleMembers.kt` |
| Dialogs, permissions, HERE traffic | `MapDialogs.kt`, `MapPermissions.kt`, `MapTraffic.kt` |

Follow, park, arrival and reroute decisions are pure code in `../map/`
(`CameraAuthority`, `FollowCamera`, `NavPolicy`). Change the rule there, not in a
composable.

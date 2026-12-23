# `shared/`: Kotlin Multiplatform core (Android and iOS)

Packages under `src/commonMain/kotlin/com/jellemax/detour/`:

| Package | Holds |
| --- | --- |
| `data/` | stores, API and sync clients, routing, settings |
| `drive/` | live-drive logic: warnings, speed tracking, convoy relay, traffic |
| `presentation/` | `<Screen>Presenter` and `<Screen>State` |

Before editing:

- `commonMain` must compile for iOS: no Android or Apple types, no `Dispatchers`
  (callers choose), no logger.
- Wall clock is `nowMs()` in `data/Angles.kt`.
- No new `expect` concern and no new interface with one implementation.
- `app/src/test/.../arch/ArchitectureTest.kt` enforces several of these.
- Tests: `src/commonTest/`. Build:
  `./gradlew :shared:testDebugUnitTest :shared:compileCommonMainKotlinMetadata`
- Where new logic belongs: the `detour-shared-core` skill.

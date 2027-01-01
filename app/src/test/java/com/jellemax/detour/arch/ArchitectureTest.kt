package com.jellemax.detour.arch

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The parts of docs/guidelines/checklist.md a machine can check, so a review —
 * human or agent — can't wave them through. Each test cites the section it
 * holds; read that section before changing a test or an allowlist.
 *
 * Allowlists are ratchets: they record what was already there when the rule
 * landed. They may shrink, never grow, and an entry that no longer applies
 * fails the build until it is deleted — so a fix gets locked in.
 *
 * Runs in :app because :app's unit tests already run in CI; it reads
 * :shared's sources as text, it doesn't link them.
 */
class ArchitectureTest {

    /** Main source sets only — tests may do what they like. */
    private val files: List<KoFileDeclaration> = run {
        val main = Regex("^(app/src/main|shared/src/\\w+Main)/")
        (Konsist.scopeFromDirectory("app/src").files + Konsist.scopeFromDirectory("shared/src").files)
            .filter { main.containsMatchIn(it.rel) }
    }
    private val commonMain = files.filter { it.rel.startsWith("shared/src/commonMain/") }

    @Test
    fun `no MutableStateFlow is visible outside its owner - section 4`() {
        val offenders = files.flatMap { f ->
            f.properties(includeNested = true)
                .filter { "MutableStateFlow" in it.text.substringBefore("{") }
                .filterNot { it.hasPrivateModifier || it.hasInternalModifier }
                .map { "${f.rel}: ${it.name}" }
        }
        assertTrue(
            "Expose a StateFlow; keep the MutableStateFlow private, or internal for a test (state.md §4):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `commonMain has no Dispatchers or withContext - section 2_1`() {
        val banned = setOf("kotlinx.coroutines.Dispatchers", "kotlinx.coroutines.*")
        // withContext(NonCancellable) is §2.1's one exception: it picks no dispatcher.
        val dispatching = Regex("""withContext\((?!NonCancellable\))""")
        val offenders = commonMain.filter { f ->
            f.imports.any { it.name in banned } ||
                (f.imports.any { it.name == "kotlinx.coroutines.withContext" } && dispatching.containsMatchIn(f.text))
        }.map { it.rel }
        assertTrue(
            "commonMain APIs are `suspend`; the caller picks the dispatcher (architecture.md §2.1):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `data and drive do not depend on presentation - section 3`() {
        val offenders = commonMain
            .filter { "/detour/data/" in it.rel || "/detour/drive/" in it.rel }
            .filter { f -> f.imports.any { it.name.startsWith("com.jellemax.detour.presentation") } }
            .map { it.rel }
        assertTrue(
            "presentation/ reads data/ and drive/, never the reverse (architecture.md §3):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /**
     * An interface in commonMain is a port, and a port needs more than one
     * implementation (multiplatform.md §5.2). Implementations live partly in
     * Swift, where this test can't see, so the check is a registry: a new
     * interface fails here until someone names its implementations below.
     * Sealed interfaces are sum types, not ports, and are exempt.
     */
    @Test
    fun `every commonMain interface is a registered port - section 5_2`() {
        val ports = mapOf(
            "Prefs" to "SharedPrefsStore, KeystorePrefs, UserDefaultsPrefs, KeychainPrefs",
            "RelaySocket" to "OkHttpRelaySocket (app), UrlSessionRelaySocket (iOS)",
            "BearerSource" to "Auth::bearer (app), AuthBearerSource (iOS)",
        )
        val found = commonMain.flatMap { f ->
            f.interfaces(includeNested = true).filterNot { it.hasSealedModifier }.map { it.name }
        }.toSet()
        assertTrue(
            "Unregistered commonMain interface(s) ${found - ports.keys}: one implementation should be an " +
                "`object` (multiplatform.md §5.2); with two or more, add it to `ports` naming them.",
            (found - ports.keys).isEmpty(),
        )
        assertTrue("Stale `ports` entries, delete them: ${ports.keys - found}", (ports.keys - found).isEmpty())
    }

    /**
     * boundaries.md §8: 1,000 lines per file is the hard limit. Files already
     * over it are pinned at their size when this landed — they may shrink, not
     * grow. Raising a number here is a visible decision in the diff; §8.4 says
     * why splitting just to get under it is sometimes the wrong move.
     */
    @Test
    fun `files stay under 1000 lines - section 8`() {
        val pinned = mapOf(
            // +4: #472 car-started flag on the nav start intent; +5: #500 precise-only trip start
            // +10: #590 saved-spin id on the nav start intent, carried to the saved trip
            // +13: #822 event-log lines at the start/stop/dormancy sites (helpers in Dormancy.kt, TripSession)
            // -78: #1106 TripStats, Fix to own files; pickObd2Address into VehicleLinks.kt
            // -77: #1107 speed-source chain (fresh*Telemetry, resolveDisplaySpeedMps, FixSpeed) to FixSpeed.kt
            // +2: #1065 heap breadcrumb's trace-point count and its import (logic in shared HeapLog)
            // -240: #1108 per-fix pipeline (resolveSpeed..updateRoadType, cappedFixDtSec) to TripFixPipeline.kt
            // -52: #1109 fog trace to FogTraceRecorder.kt; +20: the class comment on what stays and why
            // +3: LeanLogger recording start/stop at the trip boundaries (body in ble/LeanLoggerRecorder.kt)
            // +3: LeanLogger start moved to startMotionSensors (tracksLean gate) with its speed lambda
            // +2: LeanLogger stop when the trip's mode stops tracking lean, and its comment line
            // +1: LeanLoggerRecorder::freshLeanDeg arg to RideMotionSensors (wraps the call to a second line)
            // -4: lean speed gate uses the shared LeanGaugeTracker.MIN_PEAK_SPEED_MPS (its KDoc says why)
            // +2: #1230 MinimapFeed call in onLocation and its import (body in ble/MinimapFeed.kt)
            "app/src/main/java/com/jellemax/detour/tracking/TripTrackingService.kt" to 1399,
            // +3: #456 stale-destination guard; +1: #485 MapSurface import; -1: #432 route-fetch guard
            // -14: #531 fitTo + SpeedIsland extraction; +11: #532 location recovery; +1: #511 R import
            // +2: #549 camera banner and the island's gap under it
            // +16: #427 Back cancels candidates, restored candidates re-framed
            // +3: #439 route tile prefetch at nav start
            // +4: #645 traffic loop call and its comment, traffic banner, withTrafficDelay import
            // +5: #589 save-spin callbacks and the saved-loop sheet open
            // +11: #649 the break/regroup controls' call site (the controls live in MapBreakRegroup.kt)
            // +3: #647 convoy gap voice and banner (both in MapConvoyGap.kt)
            // +1: #590 FollowedRoute import (the claim is on the existing recordTrip line)
            // +4: #902 the idle dim's touch holder, its call and their two imports (both in ui/map/MapIdleDimmer.kt)
            // +19: #921 "Loop via here" through spin(), the pin's PinActions/LoopResultActions call sites
            // +1: #922 loopViaPinKept import (guard body in map/TurnaroundRun.kt)
            // +2: #1027 route preview call (body in MapRoutePreview.kt), guidedTo on stop and in the holder publish
            // -444: #1103 split (#1110-#1115) into same-package Map* files; MapScreen's KDoc says why the rest stays
            "app/src/main/java/com/jellemax/detour/ui/MapScreen.kt" to 1036,
            // +35: #648 break/regroup flows and sends (the state itself is in ConvoyBreakRegroup.kt)
            // +22: #1310 a refused join asks for membership and drops a convoy the rider is no longer in
            "shared/src/commonMain/kotlin/com/jellemax/detour/drive/ConvoyRelay.kt" to 1265,
            // +10: #653 traffic layers held and refilled on a replacement surface, as cameras are
            // +12: night mode, setDarkTheme restyles the live map on a head-unit day/night flip
            "app/src/main/java/com/jellemax/detour/car/CarMapRenderer.kt" to 1027,
            // +11: #902 dimMapWhenIdle (flow, load, setter), 9 over the limit; one bag of
            // independent prefs with no second owner to hand a slice to yet
            // +11: #977 notificationsEnabled (flow, load, setter), same bag; the
            // policy it feeds lives in NotificationGate.kt
            "shared/src/commonMain/kotlin/com/jellemax/detour/data/Settings.kt" to 1019,
        )
        assertUnderLimit(1000, pinned, files.associate { it.rel to it.text.count { c -> c == '\n' } })
    }

    /**
     * boundaries.md §8: 100 lines per function. detekt's LongMethod already
     * holds this for :app, so this covers :shared, which detekt doesn't scan.
     */
    @Test
    fun `shared functions stay under 100 lines - section 8`() {
        val pinned = mapOf(
            // -7: #778 moved the trip write-back into writeBackTrips
            // +1: #1296 the uploaded places, captured for the write-back
            "shared/src/commonMain/kotlin/com/jellemax/detour/data/SyncClient.kt#syncLocked" to 105,
            "shared/src/commonMain/kotlin/com/jellemax/detour/drive/ConvoyRelay.kt#run" to 126,
            "shared/src/commonMain/kotlin/com/jellemax/detour/data/CirclePresence.kt#tick" to 108,
            // +3: #587 the three graph-dependent avoid options; +1: #902 dim_map_when_idle
            // +1: #977 notifications_enabled
            "shared/src/commonMain/kotlin/com/jellemax/detour/data/Settings.kt#init" to 106,
            "shared/src/commonMain/kotlin/com/jellemax/detour/drive/ConvoyRelay.kt#attempt" to 104,
        )
        val sizes = files.filter { it.rel.startsWith("shared/") }
            .flatMap { f ->
                f.functions(includeNested = true, includeLocal = true)
                    .map { "${f.rel}#${it.name}" to it.text.lines().size }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, v) -> v.max() }
        assertUnderLimit(100, pinned, sizes)
    }

    /**
     * detekt's baselines record findings that predate it. Running
     * `detektBaseline` again would quietly absorb new ones, so each baseline's
     * size is pinned: fix a new finding rather than baselining it, and lower
     * the pin when a fix deletes entries.
     */
    @Test
    fun `detekt baselines only shrink`() {
        val pinned = mapOf(
            "config/detekt/baseline-app.xml" to 62,
            "config/detekt/baseline-shared.xml" to 34,
        )
        val errors = pinned.mapNotNull { (path, ceiling) ->
            val entries = Regex("<ID>").findAll(File(root + path).readText()).count()
            when {
                entries > ceiling -> "$path: grew to $entries entries, pinned at $ceiling — fix the finding instead"
                entries < ceiling -> "$path: shrank to $entries, lower its pin from $ceiling"
                else -> null
            }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    private fun assertUnderLimit(limit: Int, pinned: Map<String, Int>, sizes: Map<String, Int>) {
        val errors = sizes.mapNotNull { (key, size) ->
            val ceiling = pinned[key]
            when {
                ceiling == null && size > limit -> "$key: $size lines, limit $limit"
                ceiling != null && size > ceiling -> "$key: grew to $size lines, pinned at $ceiling"
                else -> null
            }
        } + pinned.mapNotNull { (key, ceiling) ->
            val size = sizes[key]
            when {
                size == null || size <= limit -> "$key: now ${size ?: "gone"}, delete its pinned entry"
                size < ceiling -> "$key: shrank to $size, lower its pinned entry from $ceiling"
                else -> null
            }
        }
        assertTrue("boundaries.md §8:\n" + errors.joinToString("\n"), errors.isEmpty())
    }

    private val KoFileDeclaration.rel: String get() = path.removePrefix(root)

    private companion object {
        // Unit tests run with the module directory as the working directory.
        val root = File("..").canonicalPath + "/"
    }
}

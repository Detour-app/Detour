import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    // Navigation 3 persists the back stack through kotlinx-serialization, so the
    // Destination keys need the serialization compiler plugin. The runtime
    // library was already a dependency below; only the plugin is new.
    id("org.jetbrains.kotlin.plugin.serialization")
}

// FCM is opt-in by build. The Google Services plugin needs a google-services.json
// (a specific Firebase project's config, tied to the app's applicationIds); a
// self-hoster who has none should still get a building, running app with push
// simply inactive. So apply the plugin only when the file is actually present —
// its absence then never fails the build, and FirebaseApp is never initialised,
// which is exactly what Push.available() checks for at runtime.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Routing server defaults baked into the APK. Read from local.properties
// (local builds) or environment (CI, via GitHub secrets). All optional.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun routingCfg(propKey: String, envKey: String): String =
    localProps.getProperty(propKey) ?: System.getenv(envKey) ?: ""

// The four services can sit behind one hostname, path-routed by the tunnel:
// /route to GraphHopper, /api to Photon, /live to the convoy relay, anything
// else to the sync server. Those paths are exactly what each client already
// appends to its base URL, so a single `server.url` is enough to reach all
// four. The per-service keys below still win wherever they're set, so a
// split deployment (a hostname each, which is what this started as) keeps
// working unchanged.
val serverUrl = routingCfg("server.url", "SERVER_URL").trimEnd('/')

fun serviceUrl(propKey: String, envKey: String): String =
    routingCfg(propKey, envKey).ifBlank { serverUrl }

// The sync + social API serves everything under /api. Deliberately *not*
// defaulted to `serverUrl`: the path routing above already hands /api to
// Photon, so this service needs a hostname of its own (or an ingress rule ahead
// of that one), and quietly pointing it at the geocoder would surface as
// unparseable JSON rather than as "not configured".
val apiUrl = routingCfg("api.url", "API_URL").trimEnd('/')

// The realm that issues rider tokens, e.g.
// https://idp.example.com/realms/detour. Blank means signing in is impossible
// and every social feature behaves as it does when signed out — which is what a
// CI build with no secrets wants.
val idpIssuer = routingCfg("idp.issuer", "IDP_ISSUER").trimEnd('/')

// The relay is the one service that can't just take the base as-is: it's a
// WebSocket. It is an ordinary endpoint of the API now rather than a listener on
// its own port, so it derives from `api.url` and sits under the same /api prefix
// and the same bearer auth as every other call — not from `server.url`, which
// path-routes /api to the geocoder.
fun liveUrl(): String {
    val explicit = routingCfg("live.url", "LIVE_SERVER_URL")
    if (explicit.isNotBlank()) return explicit
    return when {
        apiUrl.startsWith("https://") -> "wss://" + apiUrl.removePrefix("https://") + "/api/live"
        apiUrl.startsWith("http://") -> "ws://" + apiUrl.removePrefix("http://") + "/api/live"
        else -> ""
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    // The namespace stays on the original name: it's the Kotlin package and the
    // R class, invisible outside the build. Only applicationId is the identity
    // Play and the device see, and Play fixes it permanently at first upload.
    namespace = "com.jellemax.detour"
    // 37.1: compose-bom 2026.12.00 (#1256) refuses to build against 37.0.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "io.github.maxke24.detour"
        minSdk = 26
        targetSdk = 36
        versionName = "4.47.6"
        // Derived from versionName instead of a CI run counter, so the code
        // Play sees always matches the name shown to riders and a workflow
        // rename/reset can't drop it back below an already-published code
        // (see CONTRIBUTING.md "Versioning").
        val (major, minor, patch) = versionName!!.split(".").map { it.toInt() }
        require(minor < 100 && patch < 100) {
            "versionName $versionName doesn't fit major*10000 + minor*100 + patch"
        }
        versionCode = major * 10000 + minor * 100 + patch

        buildConfigField("String", "ROUTING_URL",
            "\"${serviceUrl("routing.url", "ROUTING_SERVER_URL")}\"")
        buildConfigField("String", "API_URL", "\"$apiUrl\"")
        buildConfigField("String", "IDP_ISSUER", "\"$idpIssuer\"")
        buildConfigField("String", "GEOCODER_URL",
            "\"${serviceUrl("geocoder.url", "GEOCODER_URL")}\"")
        // Convoy live-location/PTT relay: a WebSocket surface of its own, so it
        // needs its own scheme and path rather than the plain base URL. Nothing
        // serves it at the moment — see Features.liveRelay in shared/.
        buildConfigField("String", "LIVE_URL", "\"${liveUrl()}\"")
        // The repository whose releases this build updates itself from. Blank
        // here, which makes the whole feature inert; only githubRelease below
        // fills it in. A local build is signed with a different key and could
        // never install a CI APK anyway.
        buildConfigField("String", "UPDATE_REPO", "\"\"")
        // The commit this build was made from, and whether updates follow the
        // rolling `dev` pre-release (compared by that commit) rather than the
        // latest release (compared by version). Only debug below sets either.
        buildConfigField("String", "BUILD_SHA", "\"\"")
        buildConfigField("boolean", "UPDATE_FOLLOWS_DEV", "false")

        // Where convoy invite links open (#764): `<api.url>/convoy-invite`, the
        // link shared/'s convoyInviteLink builds for the baked server. Android
        // verifies the App Link against /.well-known/assetlinks.json on that
        // host, which only the deployment can publish. A build with no api.url
        // gets a reserved .invalid host that never verifies, so the filter
        // claims nothing. A server typed in Settings isn't covered either: a
        // manifest can't follow a runtime setting, and pasting still works.
        val appLink = URI(apiUrl.ifBlank { "https://detour.invalid" })
        manifestPlaceholders["appLinkHost"] = appLink.host
        manifestPlaceholders["appLinkPath"] = appLink.path.trimEnd('/') + "/convoy-invite"
    }

    // Release signing reads from the environment rather than local.properties:
    // the keystore never touches disk in this repo or a contributor's checkout,
    // only CI's ephemeral runner (decoded from a GitHub secret) or a maintainer's
    // own shell. Signing is only configured when RELEASE_KEYSTORE is set, so an
    // unsigned/local release build (or plain assembleDebug) is unaffected.
    val releaseKeystore = System.getenv("RELEASE_KEYSTORE")
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // Distinct package so a debug build installs alongside the
            // release-signed app instead of forcing an uninstall (which would
            // take the trip history with it).
            applicationIdSuffix = ".debug"
            // CI's dev build (.github/workflows/dev.yml) is signed with the
            // release key: the runner's own debug key is new every run, so
            // each build would refuse to update over the last one and force
            // an uninstall. Absent locally, so a plain assembleDebug keeps the
            // Android debug key.
            if (releaseKeystore != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            // The dev build updates itself from the `dev` pre-release dev.yml
            // publishes on every push to main (#1064). Actions sets
            // GITHUB_REPOSITORY and GITHUB_SHA in every job, so no workflow
            // passes anything. Off without the release key too: a build signed
            // with a throwaway debug key (a local one, a fork without the
            // secret) can never install the next build over itself.
            // UPDATE_REPO wins over GITHUB_REPOSITORY, as for githubRelease.
            val devSha = System.getenv("GITHUB_SHA").orEmpty()
            val devRepo = if (devSha.isBlank() || releaseKeystore == null) "" else
                System.getenv("UPDATE_REPO") ?: System.getenv("GITHUB_REPOSITORY").orEmpty()
            buildConfigField("String", "UPDATE_REPO", "\"$devRepo\"")
            buildConfigField("String", "BUILD_SHA", "\"$devSha\"")
            buildConfigField("boolean", "UPDATE_FOLLOWS_DEV", "true")
        }
        release {
            // R8 shrinks and obfuscates; MapLibre and Play Services ship their
            // own consumer proguard rules so this is expected to be near
            // friction-free. mapping.txt from this build is published alongside
            // the release APK so stack traces from issues stay de-obfuscatable.
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseKeystore != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            // The Play bundle's default routing server, so a fresh install can
            // navigate: Google's review rejected one that could not. A server
            // the rider sets up still wins. PLAY_ROUTING_URL is only set for
            // the bundle, in build.yml; without it this build bakes in nothing.
            val playRoutingUrl = routingCfg("play.routing.url", "PLAY_ROUTING_URL")
            if (playRoutingUrl.isNotBlank()) {
                buildConfigField("String", "ROUTING_URL", "\"$playRoutingUrl\"")
            }
        }
        // The APK published to GitHub Releases, and the only build allowed to
        // update itself. Identical to release in every other way — same R8
        // config, same signing, same applicationId — so the artifact a rider
        // installs is the release build plus one permission.
        //
        // A separate build type because the permission has to be absent from
        // the Play bundle, and a manifest source set keys off a variant. Play
        // is built with bundleRelease, which stays on `release` and never sees
        // REQUEST_INSTALL_PACKAGES. A build type rather than a flavor for the
        // reason the automotive block below gives: a flavor dimension renames
        // every existing variant task.
        create("githubRelease") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            // Passed by CI as github.repository, so a fork's build points at
            // the fork. Only this build type: the Play bundle must not offer
            // an update from GitHub, and its manifest has no service to run one.
            buildConfigField("String", "UPDATE_REPO",
                "\"${System.getenv("UPDATE_REPO") ?: ""}\"")
            // Back to defaultConfig's: the Play bundle's default server is not
            // for the APK, whose riders bring their own.
            buildConfigField("String", "ROUTING_URL",
                "\"${serviceUrl("routing.url", "ROUTING_SERVER_URL")}\"")
        }
        // A test harness for the car/ screens, never shipped. On a phone the
        // CarAppService is driven by the Android Auto host on the head unit, so
        // none of car/ can run without one — which is why #37's defects in
        // CarMapRenderer have gone unverified through two pull requests. On
        // Android Automotive OS the same CarAppService is hosted on-device by
        // CarAppActivity, from androidx.car.app:app-automotive, so an AAOS
        // emulator runs those screens with no head unit at all.
        //
        // A build type rather than a product flavor deliberately: a flavor
        // dimension renames every existing variant task (assembleDebug becomes
        // assemblePhoneDebug), which would break .github/workflows/build.yml and
        // a dozen references across .claude/skills. A build type only adds
        // assembleAutomotive and leaves the existing names alone.
        create("automotive") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".automotive"
            // initWith copied debug's dev-channel updater; this build has
            // neither the manifest entries to run it (src/debug's manifest is
            // not merged here) nor a release of its own to follow.
            buildConfigField("String", "UPDATE_REPO", "\"\"")
            buildConfigField("boolean", "UPDATE_FOLLOWS_DEV", "false")
            // Nothing depends on this build type's output, but AGP needs a
            // fallback for any dependency that publishes debug/release only.
            matchingFallbacks += listOf("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // `initWith` above copies a build type's *settings*, not its sources. Both
    // derived types therefore see neither `src/debug/` nor `src/release/`, which
    // is invisible until something exists once per variant — ReplayFixGate does
    // (the real filter for a replay rig, a no-op for a shipped app), and
    // :app:compileGithubReleaseKotlin was the first thing to say so, in CI,
    // after :app:assembleRelease had passed locally.
    //
    // githubRelease is a release and takes the no-op; automotive is a debug and
    // takes the filter, which also brings the debug receivers along — unused
    // there, since the manifest entries that register them are in
    // src/debug/AndroidManifest.xml.
    sourceSets {
        getByName("githubRelease").kotlin.directories.add("src/release/java")
        getByName("automotive").kotlin.directories.add("src/debug/java")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    // Roulette/routing/trip logic, shared verbatim with the iOS app in iosApp/.
    implementation(project(":shared"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // @Preview (ErrorState, #989): the annotation ships in release, the renderer in debug only.
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // Release notes are GitHub's generated Markdown, rendered in Settings →
    // "What's new" (#357). 0.46.0 needs compileSdk 37 and dropped the
    // `linkText` / `inlineCodeText` / `codeText` colours and the `link` style:
    // ReleaseNotes.kt carries those in `textLink` and the code styles (#765).
    //
    // No `-coil3` artifact and no `imageTransformer` is passed, so a Markdown
    // image cannot be fetched: opening the expander makes no request of its own,
    // to any host a release author chose. That is omission, not a setting to
    // regress — GitHub's generator emits no images, so nothing is lost.
    implementation("com.mikepenz:multiplatform-markdown-renderer-android:0.46.0")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.46.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.20.0")
    // Custom Tabs, for the sign-in leg. A native app must not put the identity
    // provider's login form in a WebView (RFC 8252): a tab keeps the address bar
    // and the browser's own session, so the user can see who they are typing a
    // password into and does not type it again on the next device.
    implementation("androidx.browser:browser:1.10.0")
    // Navigation 3: the app owns the back stack as a snapshot-state list and
    // NavDisplay observes it, so a transition knows whether the list grew or
    // shrank instead of inferring it from a hand-maintained depth. See
    // app/.../nav/Destination.kt and #68.
    implementation("androidx.navigation3:navigation3-runtime:1.1.7")
    implementation("androidx.navigation3:navigation3-ui:1.1.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    // ProcessLifecycleOwner: convoy alerts post only while the app is in the background (#906).
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.1")
    implementation("com.google.android.gms:play-services-location:21.4.0")
    // Android Auto: projects a car-screen "Spin" flow onto the head unit.
    implementation("androidx.car.app:app:1.7.0")
    // Only for the `automotive` build type: app-automotive adds CarAppActivity,
    // the on-device host that renders the same CarAppService's templates on
    // Android Automotive OS. Same version as :app above, so this pulls no new
    // transitive graph — it is the host half of a library the app already uses.
    "automotiveImplementation"("androidx.car.app:app-automotive:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")
    // Parked-state circle position sync (#90): the 2-min loop inside
    // TripTrackingService dies when the service stops while parked, so a
    // 15-min periodic worker carries the "still here" post + on-device
    // circle geofence evaluation from then on. WorkManager's own persistence
    // survives reboot.
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // WebSocket client for the convoy live-location/PTT relay - Android has
    // no built-in WS client and hand-rolling RFC 6455 framing isn't worth it.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    // Firebase Cloud Messaging ONLY — the push transport (docs/PUSH.md). No BOM,
    // no other Firebase product (no Firestore/Database/Analytics/Auth): this is
    // the sole com.google.firebase dependency and it pulls in none of those.
    implementation("com.google.firebase:firebase-messaging:26.0.3")
    // :shared's CircleEvents.placeEventFromRelayFrame takes a kotlinx
    // JsonObject, but shared/build.gradle.kts declares kotlinx-serialization
    // as `implementation`, not `api` - Gradle doesn't leak that onto a
    // consumer's compile classpath, so it has to be declared here too,
    // pinned to the same version shared uses to resolve to one identical
    // class rather than risk two.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // QR generation only (#762, owner decision): the convoy invite link as a code
    // a rider beside the host can scan. Core alone is pure Java with no camera
    // or scanner; ui/QrCode.kt draws its matrix in Compose, no bitmap.
    implementation("com.google.zxing:core:3.6.0")
    // Plain JUnit4, the default AGP test runner wires up for testDebugUnitTest
    // with no extra plugin - app/ had no unit tests before PlaceNotifications'
    // catch-up planning logic, which is pure Kotlin and worth covering.
    testImplementation("junit:junit:4.13.2")
    // The update downloader's resume logic is HTTP behaviour - 206 vs 200,
    // Content-Range, ETag - and a fake that returns canned bytes would assert
    // the fake rather than the protocol. Same OkHttp version as the
    // implementation dependency above, so one upgrade moves both.
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    // Parses the Kotlin sources of both modules so ArchitectureTest can hold
    // docs/guidelines rules that detekt has no rule for (§4, §5, §8).
    testImplementation("com.lemonappdev:konsist:0.18.1")
}

// testdata/nav/golden/ holds recorded GraphHopper routes and the navigation
// transcripts the drive simulator must produce over them (GoldenRouteTest,
// docs/NAVIGATION_TEST_BENCH.md T1). An input, so a re-recorded route re-runs
// the unit tests instead of being skipped as up to date. DETOUR_GOLDEN_UPDATE=1
// rewrites the transcripts instead of comparing; it is an input too, so that
// run is never served from the cache.
tasks.withType<Test>().configureEach {
    val golden = rootProject.layout.projectDirectory.dir("testdata/nav/golden")
    inputs.dir(golden).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("navGolden")
    systemProperty("detour.navGoldenDir", golden.asFile.absolutePath)
    val update = providers.environmentVariable("DETOUR_GOLDEN_UPDATE").orElse("")
    inputs.property("navGoldenUpdate", update)
    systemProperty("detour.navGoldenUpdate", update.get())
}

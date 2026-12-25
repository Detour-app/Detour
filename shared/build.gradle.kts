plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    android {
        namespace = "com.jellemax.detour.shared"
        // 37.1: compose-bom 2026.12.00 (#1256) refuses to build against 37.0.
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 26
        // The JVM tests under src/androidHostTest (real filesystem, no device).
        withHostTest {}
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // expect/actual classes are still flagged Beta; Prefs is exactly the case
    // the feature exists for, and the warning is noise on every compile.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    // Device, Apple-silicon simulator, Intel simulator. All three are declared
    // unconditionally so the Gradle model is identical everywhere; the Native
    // compilations simply cannot be *invoked* off macOS, which is fine — Linux
    // CI and local Linux builds only ever touch the android + metadata tasks.
    listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach { target ->
        target.binaries.framework {
            baseName = "DetourShared"
            // Static: the Xcode side then embeds one .framework with no
            // dylib-copy phase, and Kotlin/Native's own runtime comes along
            // inside it rather than needing to be shipped separately.
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            // Encodes JSON straight into an okio sink (the /sync body, #1291).
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-okio:1.13.0")
            implementation("io.ktor:ktor-client-core:3.6.3")
            // ContentEncoding (transparent gzip on responses) ships separately
            // from core.
            implementation("io.ktor:ktor-client-encoding:3.6.3")
            implementation("com.squareup.okio:okio:3.18.2")
            // The auto-theme's local clock hour and the nav ETA's zone;
            // java.util.Calendar has no common equivalent. `implementation` is
            // enough only because no *public* declaration a consumer calls
            // takes a TimeZone: Kotlin resolves every parameter type of a
            // called function whether or not the caller passes it, so one such
            // parameter would force this back to `api`. navStateFrom keeps its
            // zone-taking form `internal` for exactly that reason.
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.9.1")
        }
        androidMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:3.6.3")
        }
        iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:3.6.3")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // okio's own in-memory FileSystem, so the migration in
            // AccountFiles is testable without touching a real disk. Test-only,
            // and pinned to the version commonMain already uses for okio
            // itself. This is what finally makes Platform.kt's "a fake in
            // tests" true — nothing had ever supplied one.
            implementation("com.squareup.okio:okio-fakefilesystem:3.18.2")
        }
    }
}

/**
 * Builds the framework for whatever Xcode is currently targeting and drops it
 * somewhere with a stable name, so the Xcode project can hardcode one search
 * path instead of one per architecture/configuration.
 *
 * Xcode passes CONFIGURATION and SDK_NAME through as Gradle properties (see
 * iosApp/project.yml); the defaults are what a plain `./gradlew packForXcode`
 * from the command line should do, which is the simulator debug build.
 */
tasks.register<Sync>("packForXcode") {
    val configuration = (findProperty("xcode.configuration") as? String) ?: "Debug"
    val sdk = (findProperty("xcode.sdk") as? String) ?: "iphonesimulator"
    val targetName = when {
        sdk.startsWith("iphoneos") -> "iosArm64"
        // Simulator slice has to match the *host*, not the phone: an Apple
        // silicon Mac runs an arm64 simulator, an Intel one x86_64.
        System.getProperty("os.arch") == "aarch64" -> "iosSimulatorArm64"
        else -> "iosX64"
    }
    // Xcode spells these "Debug"/"Release"; Kotlin wants the enum. Anything
    // else (a custom Xcode configuration) links release, which is the safer
    // guess for a build that isn't plainly a debug one.
    val buildType = if (configuration.equals("debug", ignoreCase = true)) {
        org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.DEBUG
    } else {
        org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE
    }
    val framework = kotlin.targets.getByName<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>(targetName)
        .binaries.getFramework(buildType)

    dependsOn(framework.linkTaskName)
    from(framework.outputDirectory)
    into(layout.buildDirectory.dir("xcode-frameworks"))
}

// The KMP library plugin names the host-test task testAndroidHostTest. CI
// (.github/workflows/build.yml, ios.yml) and the skills still call
// :shared:testDebugUnitTest, the com.android.library name, so keep it as an alias.
tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Alias of testAndroidHostTest, the task name before the KMP library plugin."
    dependsOn("testAndroidHostTest")
}

// testdata/web-parity/ holds the fixtures the web planner's copies of shared
// rules are tested against (WebParityRoutesTest here, vitest in web/). An
// input, so a fixture-only change re-runs the host tests instead of being
// skipped as up to date.
tasks.withType<Test>().configureEach {
    val webParity = rootProject.layout.projectDirectory.dir("testdata/web-parity")
    inputs.dir(webParity).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("webParity")
    systemProperty("detour.webParityDir", webParity.asFile.absolutePath)
}

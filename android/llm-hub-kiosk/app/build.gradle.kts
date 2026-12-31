// app/build.gradle.kts — the llm-hub Android monitor (io.llmhub.monitor).
//
// Plan §17.12 step 1 / §13.2: applicationId io.llmhub.monitor, minSdk 19,
// compileSdk/targetSdk 34, NO external runtime dependencies — the Android
// SDK plus the framework org.json only — plus the one-way project
// dependency on the shared :common library (owner decision Q35).
//
// Java 8 source/target (owner decision Q39: the rig-web kiosk is the
// stack base — the monitor compiles at the same level, so the code
// avoids java.time/streams and other above-minSdk APIs; the lint NewApi
// gate enforces it).
//
// The release signing config is wired by the release pipeline through the
// LLM_HUB_KEYSTORE_* environment variables (plan §13.9); the debug build
// uses the standard debug keystore.

plugins {
    id("com.android.application")
}

// The version of the whole llm-hub subproject (owner directive
// 2026-12-31: one version makes the rolled build identifiable — the
// hub binary, the monitor API and this APK): read from llm-hub/VERSION
// at configuration time — the single source of truth shared with the
// hub binary (the Go side stamps the same file via ldflags in
// llm-hub/Makefile dev/build). The path resolves from the repository
// root (rootDir is android/, so ../../llm-hub/VERSION relative to this
// module). A stripped checkout without the file falls back to "0.1.0"
// so the build still configures.
val llmHubVersionFile = rootDir.parentFile?.resolve("llm-hub/VERSION")
val llmHubVersion = llmHubVersionFile
    ?.takeIf { it.isFile }
    ?.readText()
    ?.trim()
    ?.ifEmpty { null }
    ?: "0.1.0"

android {
    namespace = "io.llmhub.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.llmhub.monitor"
        minSdk = 19
        targetSdk = 34
        versionCode = 1
        versionName = llmHubVersion
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        // Java 8 language level, no core library desugaring (Q39 parity
        // with the rig-web kiosk): the code must avoid java.time/streams
        // (they need desugaring on API 19).
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

}

// Verbose unit-test output: the Groovy build configured this through
// testOptions.unitTests.all; the Kotlin DSL equivalent targets the Test
// tasks directly (the module's only Test tasks are the unit-test ones —
// there is no androidTest source set). Same effect: passed/failed/skipped
// events with full exception format.
tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat =
            org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The unit-test compile tasks need the full JDK platform for the golden
// PNG fixtures of plan §17.12 step 10 (QrDecoderTest decodes them with
// javax.imageio.ImageIO from java.desktop) and the Java 11 String.repeat
// the two test files use. AGP branches on the source level
// (JavaCompileUtils.configureProperties, AGP 8.5.2):
//   - Java 9+ sources: a JdkImageInput argument provider adds
//     `--system <jlink image>` carrying only java.base — dropped below;
//   - Java 8 sources (the Q39 parity level): instead the task's
//     bootstrapClasspath is pinned to the Android platform boot classpath
//     (the java.* subset, no java.desktop) — nulled below, which omits
//     the -bootclasspath flag entirely so javac compiles against the
//     build JDK's system modules (exactly the state the Java 17 Groovy
//     build had after its strip; an EMPTY collection would NOT do — it
//     passes an empty -bootclasspath and javac then cannot find
//     java.lang at all). The android classes still arrive through the
//     mockable android.jar on the test compile classpath, and the tests
//     run on the full JDK regardless (JVM-only, never packaged).
// The strip is kept for the 9+ branch (a no-op at source 8, needed if
// the level ever rises again).
afterEvaluate {
    tasks.withType(JavaCompile::class.java).configureEach {
        // The UTF-8 source encoding the Groovy build set on
        // compileOptions (the kts DSL surface differs; the javac task
        // option is the level where it actually applies).
        options.encoding = "UTF-8"
        if (name.endsWith("UnitTestJavaWithJavac")) {
            options.compilerArgumentProviders.removeIf { provider ->
                provider.javaClass.name ==
                    "com.android.build.gradle.tasks.JdkImageInput"
            }
            options.bootstrapClasspath = null
        }
    }
}

dependencies {
    // The shared library (owner decision Q35): the chart engine, the
    // screen typefaces (reached through the io.llmhub.monitor.ui.Fonts
    // facade), the locale, ramp and formatter engines (R2 phase 1).
    // One-way project dependency: common knows nothing about the
    // monitor; no external runtime dependency is added (plan §13.2
    // still holds for third-party code).
    implementation(project(":common"))
    // Test-only dependencies — the runtime classpath stays the Android
    // SDK plus the framework org.json only (plan §13.2). JUnit 4 runs
    // the JVM unit tests of net/ and tools/ (plan §17.12 step 10); the
    // test-only org.json artifact replaces the stubbed org.json of the
    // mockable android.jar on the JVM test classpath (interpretation in
    // the 4A report; it is not packaged into the APK).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

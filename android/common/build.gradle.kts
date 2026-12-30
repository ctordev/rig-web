// common — the shared Android library both kiosks depend on one-way
// (owner decision Q35, 2026-12-29): canvas drawing helpers, the screen
// typefaces, the API-level compatibility forks and the chart engine.
// Pure Java, androidx-free (android.useAndroidX=false repo-wide),
// Java 8 source/target — the rig-web kiosk's compile level; the
// llm-hub monitor (Java 17) compiles against it without issues.
plugins {
    id("com.android.library")
}

android {
    namespace = "org.rigweb.android.common"
    compileSdk = 34

    defaultConfig {
        // Same floor as both apps: the reference tablet runs Android 4.4.
        minSdk = 19
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        // The NewApi gate runs on :common too — app-lint does not fully
        // analyze library sources, so a shared helper could otherwise
        // slip an above-minSdk API past both apps' lint runs.
        abortOnError = true
        checkReleaseBuilds = true
    }

    testOptions {
        // Same stub policy as the rig-web kiosk app: unit tests run
        // against the mockable android.jar, whose methods throw
        // "not mocked" by default.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // ChartEngineTest is pure JVM; JUnit 4 only.
    testImplementation("junit:junit:4.13.2")
}

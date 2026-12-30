import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing configuration, loaded from an untracked keystore.properties.
// Lookup order: RIGWEB_KIOSK_KEYSTORE_PROPS environment variable (absolute
// path), then keystore.properties in the repository root. When absent,
// release builds stay unsigned.
val keystorePropsFile = System.getenv("RIGWEB_KIOSK_KEYSTORE_PROPS")
    ?.let { file(it) }
    ?: rootProject.file("keystore.properties")
val hasReleaseKeystore = keystorePropsFile.isFile

android {
    namespace = "org.rigweb.kiosk"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.rigweb.kiosk"
        // minSdk 19: the reference tablet runs Android 4.4 (ReviveOS).
        minSdk = 19
        // targetSdk 34 (NOT 19): Android 14+ refuses to install apps that
        // target API < 23, and Android 15 raises the bar further. A modern
        // phone must be able to install the same APK, so the target follows
        // the compile SDK; the device-level behaviour on the 4.4 tablet is
        // unchanged (the platform only applies target-gated behaviour that
        // exists on the device's API level). Version-specific behaviour
        // differences live in UiCompat only.
        targetSdk = 34
        // 0.8.4: the real hub CA pinned in the APK's second trust anchor
        // (res/raw/rigweb_hub_ca.pem was the build placeholder; fetched
        // with android/rig-web-kiosk/tools/fetch-hub-ca.sh from the deployed hub, its
        // fingerprint compared by hand with the hub deploy print) —
        // versionCode 54, checked against the rig's release manifest
        // (53/0.8.3) before the bump.
        versionCode = 60
        versionName = "0.9.0"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                val props = Properties()
                keystorePropsFile.inputStream().use { props.load(it) }
                val propsDir = keystorePropsFile.parentFile
                    ?: error("keystore.properties has no directory")
                // storeFile is resolved relative to the properties file, so
                // the same config works on the host and inside the container.
                storeFile = propsDir.resolve(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        // Java 8 language level, no core library desugaring: the code must
        // avoid java.time/streams (they need desugaring on API 19).
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        // The NewApi gate: any API usage above minSdk fails the build
        // instead of crashing with NoSuchMethodError on the 4.4 tablet.
        abortOnError = true
        checkReleaseBuilds = true
    }
    testOptions {
        // Unit tests run against the mockable android.jar, whose methods
        // throw "not mocked" by default. Geometry tests instantiate stubbed
        // classes (Paint) and override the methods they exercise, so the
        // stub defaults must not abort them (InstancePanelTest.WidthPaint).
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // The shared library (owner decision Q35): canvas drawing helpers,
    // the screen typefaces and the API-level forks. One-way dependency:
    // common knows nothing about the kiosk.
    implementation(project(":common"))
    // QR decoding (K13b provisioning): the ZXing core decoder, resolved
    // from mavenCentral into the persistent kiosk-gradle volume (the
    // build container reaches the network — verified 2026-12-26). Java
    // 8 bytecode, no transitive runtime dependencies; only the scan
    // screen (ui.ScanActivity) uses it.
    implementation("com.google.zxing:core:3.6.0")
    // Test-only: org.json for the JVM parser tests (the platform provides
    // org.json on-device).
    testImplementation("org.json:json:20231013")
    testImplementation("junit:junit:4.13.2")
}
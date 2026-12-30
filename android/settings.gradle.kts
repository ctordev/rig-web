// settings.gradle.kts — the unified Android build (owner decision Q35,
// 2026-12-29): ONE Gradle root for both kiosk apps and the shared
// library, replacing the two separate builds (kiosk/android/ and
// llm-hub/android/):
//
//   :common             shared canvas/UI code (org.rigweb.android.common)
//   :rig-web-kiosk:app  the rig-web kiosk (was kiosk/android/app)
//   :llm-hub-kiosk:app  the llm-hub monitor (was llm-hub/android/app)

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "rig-web-android"
include(":common")
include(":rig-web-kiosk:app")
include(":llm-hub-kiosk:app")

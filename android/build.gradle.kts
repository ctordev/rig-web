// Root build file: pin the Android plugins once for all modules.
// Pure Java projects: no Kotlin plugin, no AndroidX. AGP 8.5.2 (the
// rig-web kiosk's previous pin, ratification 1 of the Q35 restructure)
// requires Gradle 8.7+ — the wrapper pins exactly 8.7 — and JDK 17
// (the build image ships eclipse-temurin:17).
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
}

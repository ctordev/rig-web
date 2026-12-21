// Root build file: pin the Android plugin once for all modules.
// Pure Java project: no Kotlin plugin, no AndroidX.
plugins {
    id("com.android.application") version "8.5.2" apply false
}
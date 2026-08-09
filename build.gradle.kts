// Root build file. Plugin versions declared here, applied per-module.
plugins {
    // AGP 8.6.1 refuses compileSdk 36 ("requires a newer Android Gradle plugin"), and Play
    // now requires targetSdk 36. 8.9.x is the first line that supports it; it in turn needs
    // Gradle 8.11+, which is why gradle-wrapper.properties moved too.
    id("com.android.application") version "8.9.2" apply false
    id("com.android.library") version "8.9.2" apply false
    // Kotlin 2.2 (K2 compiler) — required by the LiteRT-LM AAR, which is built with Kotlin 2.x
    // and pulls in kotlin-stdlib 2.2.x. On 1.9 the whole module failed with "incompatible
    // metadata version" on every stdlib call. See docs/PHASE-B-LITERT-INTEGRATION.md.
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
}

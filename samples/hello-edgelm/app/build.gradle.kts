plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.helloedgelm"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.helloedgelm"
        minSdk = 26
        // Play requires the target within a year of the latest release (API 36 from
        // 31 Aug 2026). A sample that models an out-of-date target teaches the wrong thing.
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // ── The only EdgeLM line you need ─────────────────────────────────────────
    // Pulls the thin client SDK (and its :contract) from JitPack. The permission
    // and package <queries> to reach the runtime come in automatically via manifest
    // merge — you don't touch AndroidManifest.xml.
    implementation("com.github.Chandra-Mauli-Sharma.EdgeLM:sdk:0.2.0")
    // ──────────────────────────────────────────────────────────────────────────

    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

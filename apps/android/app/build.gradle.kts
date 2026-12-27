plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.humancraft.studio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.humancraft.studio"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-P0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // BLK-001: the host that ran `clean test assembleDebug` has run out of
    // native memory (OS-level malloc failures in hs_err_pid*.log), not JVM
    // heap. The test JVM used to run in parallel with the Gradle launcher
    // JVM and the Kotlin/AAPT2/D8 worker processes; capping it to a single,
    // small-heap, never-restarted fork reduces peak concurrent native
    // memory during the test phase.
    testOptions {
        unitTests.all {
            it.maxParallelForks = 1
            it.minHeapSize = "64m"
            it.maxHeapSize = "256m"
            it.forkEvery = 0L
        }
    }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.ui:ui-tooling-preview:1.8.3")
    testImplementation("junit:junit:4.13.2")
}

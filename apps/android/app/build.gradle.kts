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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // Keep test forks serialized and bounded on hosts with limited native
    // memory; prior JVM crash logs show host allocation failures, not a
    // Java heap exhaustion that would be fixed by increasing Xmx.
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
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.8.3")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.8.3")
}

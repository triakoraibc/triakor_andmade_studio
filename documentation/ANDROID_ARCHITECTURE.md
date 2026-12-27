# Android Architecture

The Android client is a Kotlin Jetpack Compose application targeting the same versioned API as the web client. Media processing is intended to remain server-side.

The P0 Android build uses Gradle 8.11.1, Android Gradle Plugin 8.10.1, Kotlin/Compose 2.1.20, compile/target SDK 35, min SDK 26, and Java 17. `clean test assembleDebug` completed successfully; Android test source sets were `NO-SOURCE`, so no Android unit tests ran.

The API uses signed JWT role and tenant-membership claims. The upstream identity issuer and membership lifecycle remain external. P0 is not certified because the application job outbox is not wired to a processing worker; no P1 features are included.

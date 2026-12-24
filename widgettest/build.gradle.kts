plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// A stand-in launcher for CI only: it hosts the real widget, taps it as a finger would and
// checks what happens. Never part of the Pinch APK.
android {
    namespace = "dev.pinch.widgettest"
    compileSdk = 34
    defaultConfig {
        applicationId = "dev.pinch.widgettest"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

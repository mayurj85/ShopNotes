plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    // Kotlin support is built into AGP 9, so no separate kotlin-android plugin.
}

android {
    namespace = "com.example.shopnotes"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.mysteryshopnotes.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 2
        versionName = "2.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // IDE sync (e.g. VS Code's Gradle extension) sets up Compose Preview tasks for every build type,
    // which fail unless unit tests are on and include Android resources (see androidComponents below).
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

androidComponents {
    // Unit tests are only on for debug by default; Compose Preview needs them for release too.
    beforeVariants { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.glance:glance-appwidget:1.2.0")

    // CameraX: takes the Snap photo with no viewfinder on screen.
    val camerax = "1.6.1"
    implementation("androidx.camera:camera-camera2:$camerax")   // the camera engine
    implementation("androidx.camera:camera-lifecycle:$camerax") // opens/closes the camera with the activity
}

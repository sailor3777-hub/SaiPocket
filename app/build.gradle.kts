plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.saipocket.app"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "io.saipocket.app"
        minSdk = 28 // Android 9: the oldest with ImageDecoder
        targetSdk = 36
        versionCode = 6
        versionName = "0.5.1"
    }
    buildFeatures { compose = true }
    buildTypes {
        release {
            // For personal installation, not for a store: signed with this PC's debug key.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    lint { checkOnly += setOf("NewApi", "InlinedApi") }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.forkEvery = 1; it.maxParallelForks = 4 } // Compose keeps the first test's main thread, a second one in the same process is not redrawn
    }
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}

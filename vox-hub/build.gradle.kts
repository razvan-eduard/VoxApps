plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.cyclonedx)
}

android {
    namespace = "com.voxapps.hub"

    defaultConfig {
        applicationId = "com.voxapps.hub"
        minSdk = 29
        targetSdk = 36
        versionCode = 16
        versionName = "0.16"
        // This app builds no native library of its own, but the AndroidX dependencies bring some, each
        // for several ABIs. This packs those of arm64-v8a alone.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            // material-icons-extended holds thousands of icon classes. R8 drops the ones that no code
            // uses; without it, every unused one ships in the APK.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core:backup"))
    implementation(project(":core:design"))
    implementation(project(":core:ipc"))
    // For SyncDeltaKeys only: the Hub builds sync deltas itself, so it's a participant in the same
    // wire contract as the satellites' *SyncHandlers and must share their key definitions.
    implementation(project(":core:datahygiene"))
    implementation(project(":core:i18n"))
    implementation(project(":core:logging"))
    implementation(project(":core:preferences"))
    implementation(project(":core:voxconnect"))
    // PreviewView for the pairing QR scanner's camera preview (VoxConnectSettingsCard.kt) — the
    // rest of CameraX comes from :core:voxconnect's own (implementation-scoped) dependency.
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.security.crypto)

    testImplementation(libs.junit)
    testImplementation("org.json:json:20260719")
}

plugins {
    alias(libs.plugins.android.library)
    id("voxapps.android")
}
// Kotlin sources compile without a separate kotlin-android plugin alias: the Android Gradle plugin
// has Kotlin support built in, and fails a build that applies that plugin as well. Mirrors
// vendor/ppocr-sdk's build.gradle.kts (also plain android.library, also has .kt sources).

android {
    namespace = "com.voxapps.vision.ml.docquad"

    defaultConfig {
        minSdk = 29
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            consumerProguardFiles("proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.onnxruntime.android)
}

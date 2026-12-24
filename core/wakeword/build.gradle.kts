plugins {
    alias(libs.plugins.android.library)
    id("voxapps.android")
}

// Local fork of xyz.rementia:openwakeword (Apache 2.0), vendored + patched — see NOTICE.
// Kept as a plain android-library (no Compose): this module is pure detection logic.
android {
    namespace = "com.rementia.openwakeword.lib"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    sourceSets {
        getByName("main") {
            kotlin.directories += "src/main/kotlin"
        }
    }
}

dependencies {
    implementation(project(":core:audio"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    // Determined by sherpa-onnx, not chosen here. vox-commander pulls in sherpa-onnx for Piper TTS,
    // whose AAR carries its own build of ONNX Runtime at the same packaged path, and that copy is
    // the one Commander runs on (see onnxRuntimePath in vox-commander/build.gradle.kts). So this
    // artifact is present for its Java API and its libonnxruntime4j_jni.so bridge, and the bridge
    // resolves its symbols against sherpa's runtime — which only works when this version equals the
    // one sherpa bundles.
    //
    // A newer release of this artifact is therefore wrong until sherpa itself moves. `vox check
    // pairing` reads both out of a built APK and fails when they disagree, and .github/dependabot.yml
    // keeps the bot from proposing it.
    //
    // Deliberately NOT the shared gradle/libs.versions.toml catalog alias, which is the pin of
    // vox-vision's modules: there runtime and bridge come from the same artifact, and no pairing
    // applies.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.27.0")
}

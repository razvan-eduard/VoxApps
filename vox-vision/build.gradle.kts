import com.android.build.api.variant.BuildConfigField

plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    id("voxapps.dlc-libs")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.cyclonedx)
}

/*
 * How much of the native payload leaves the APK — see `voxDlc` in gradle.properties.
 *
 * One source for two decisions that must agree: whether these libs are excluded from the APK, and
 * whether the app downloads them at first launch. Vision has no optional payload at all — it is an
 * OCR app and these are what OCR needs — so `minimal` bundles every one of them.
 */
val dlcMode = (project.findProperty("voxDlc") as String?) ?: "minimal"
require(dlcMode in setOf("minimal", "full")) { "voxDlc must be 'minimal' or 'full', got '$dlcMode'" }

/**
 * Excluded from the release APK in `full` and fetched on the splash; bundled in `minimal`.
 *
 * Must stay in step with NativeLibManager.libs — and with release-vision.yml, which uploads these
 * from src/main/jniLibs (they are files in the source set, not dependency artifacts, so they exist
 * on disk for upload no matter how the APK is packaged).
 */
val dlcLibs = listOf(
    "libonnxruntime.so",
    "libopencv_core.so",
    "libopencv_imgproc.so",
    "libopencv_imgcodecs.so",
    // OpenCV 5.0 split geometric algorithms out of imgproc into a new opencv_geometry module (which
    // itself needs opencv_flann) — both are pure transitive runtime deps now, confirmed via
    // `readelf -d`: imgproc's NEEDED includes libopencv_geometry.so -> libopencv_flann.so.
    "libopencv_geometry.so",
    "libopencv_flann.so",
    // libopencv_java5.so's own NEEDED entries (readelf -d) list these two directly, even with
    // calib3d/features2d disabled at build time — OpenCV 5's java bindings link them
    // unconditionally, no APIs of ours use them.
    "libopencv_features.so",
    "libopencv_stereo.so",
    // .so name encodes OpenCV's major version (java4 for 4.x, java5 for 5.x — see
    // scripts/build_opencv_android.sh).
    "libopencv_java5.so"
)

android {
    namespace = "com.voxapps.vision"

    defaultConfig {
        applicationId = "com.voxapps.vision"
        minSdk = 29
        targetSdk = 36
        versionCode = 19
        versionName = "0.19"
        // Without this, onnxruntime-android ships all 4 ABIs (~73MB combined) even though OpenCV/
        // PaddleOCR are only ever built for arm64-v8a — mirrors the same restriction Notes/Expenses/
        // Calendar already apply.
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // material-icons-extended alone is an ~87MB unshrunk jar (thousands of icon classes);
            // without R8, every unused one ships in the APK — this is why the DEX alone was ~53MB
            // (56.7MB total APK). Was disabled while debugging an UnsatisfiedLinkError in the
            // OpenCV 5.0 upgrade (see commit 9e12b6e) that turned out to be an unrelated redundant
            // System.loadLibrary() call, already removed — proguard-rules.pro already keeps
            // org.opencv/ai.onnxruntime/com.paddle.ocr, same as it did before this was disabled.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Native packaging is NOT configured here — see the androidComponents block below the
            // android {} block for why a `packaging {}` inside a build type does not do what it
            // reads like.
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    defaultConfig {
        // A variant that packs dlcLibs in `full` too sets its own value, in the androidComponents
        // block below.
        buildConfigField("String", "DLC_MODE", "\"$dlcMode\"")
    }

    buildFeatures {
        compose = true
        // NativeLibManager builds its DLC download URL from BuildConfig.VERSION_NAME — a
        // compile-time constant that can't disagree with the running build (see its doc comment).
        buildConfig = true
    }
}

/*
 * Which native libraries each variant packages.
 *
 * This is here, and not in the `release` block, because a `packaging {}` written inside a build type
 * is not scoped to that build type: AGP 9.6.1 applies it to every variant. With `-PvoxDlc=full` the
 * release excludes below were also stripping OpenCV and onnxruntime out of *debug* builds, which
 * left them 5 libs and an UnsatisfiedLinkError away from doing any OCR at all. Only the variant API
 * scopes for real. Same defect, and the same fix, as vox-commander — where it additionally made
 * AGP's excludes look broken and cost a whole post-build stripping subsystem before it was
 * understood (docs/BUILD_TIME_DEPENDENCIES.md).
 *
 * `minimal` excludes nothing: these are ~43MB that every install downloaded on the splash anyway,
 * since Vision is an OCR app and OCR is what these are. Excluding them deferred nothing; it turned
 * one install into an install plus a mandatory download that can fail offline.
 */
androidComponents {
    onVariants { variant ->
        if (dlcMode == "full" && variant.buildType == "release") {
            variant.packaging.jniLibs.excludes.addAll(dlcLibs.map { "lib/arm64-v8a/$it" })
        } else if (dlcMode == "full") {
            // Nothing is left out of this variant, so it reports the mode under which the app loads
            // the libraries from the APK instead of downloading them.
            variant.buildConfigFields?.put(
                "DLC_MODE", BuildConfigField("String", "\"minimal\"", null)
            )
        }
    }
}

// src/main/jniLibs is written by the OpenCV build of the PP-OCR module, so each task that reads it runs
// after that one: those of the Android plugin through preBuild, and collectDlcLibs, which has no other
// dependency.
val buildOpenCv = ":vendor:ppocr-sdk:autoCompileOpenCv"

tasks.named("preBuild") {
    dependsOn(buildOpenCv)
}

tasks.named<StageDlcLibs>("collectDlcLibs") {
    dependsOn(buildOpenCv)
    // The nine libraries are source-set files written by scripts/build_opencv_android.sh, not
    // resolved dependency artifacts.
    jniDirs.from(layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a"))
    libs.set(dlcLibs)
    ifMissing.set(
        "in src/main/jniLibs — run scripts/build_opencv_android.sh before publishing DLC assets."
    )
}

// KeepRulesTest reads proguard-rules.pro, so a change there must invalidate the test task.
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation(project(":core:design"))
    implementation(project(":core:apppicker"))
    // The arithmetic that decides whether a page was read at all — the cascade's judge (see
    // ReadingCascade). Reading stays where it was; only the verdict is consulted here.
    implementation(project(":core:docread"))
    implementation(project(":core:ipc"))
    implementation(project(":core:i18n"))
    implementation(project(":core:logging"))
    implementation(project(":core:nativelibs"))
    implementation(project(":core:preferences"))
    implementation(project(":vendor:ppocr-sdk"))
    // ML-based document corner detector (see vendor/docquad-sdk/NOTICE) — brings in
    // ai.onnxruntime.* transitively; libonnxruntime.so itself is already excluded from packaging
    // above and loaded via NativeLibManager's DLC download instead, same as ppocr-sdk's own use of
    // this artifact.
    implementation(project(":vendor:docquad-sdk"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    // Persisted "selected OCR zone" setting.
    implementation(libs.androidx.datastore.preferences)

    // Camera capture for the scan screen.
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // DLC native library downloading
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    // org.json ships in android.jar at compile time; unit tests need the real implementation
    testImplementation("org.json:json:20260719")

    // Instrumented tests — real on-device runs, needed for NativeLibManagerInstrumentedTest to
    // catch native-linking regressions (UnsatisfiedLinkError etc.) that a JVM-only unit test or a
    // plain compile can never observe (see docs/BUILD_TIME_DEPENDENCIES.md's onnxruntime-android
    // section).
    androidTestImplementation(libs.androidx.junit)
    // Carries androidx.test:runner, the AndroidJUnitRunner named in testInstrumentationRunner —
    // ext:junit alone does not, and without it the test APK crashes before any test runs.
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.kotlinx.coroutines.android)
}

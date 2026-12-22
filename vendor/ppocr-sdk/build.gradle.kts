plugins {
    alias(libs.plugins.android.library)
    id("voxapps.android")
}

android {
    namespace = "com.paddle.ocr"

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

    // OpenCV is built from source (scripts/build_opencv_android.sh) rather than depending on the
    // stale, unmaintained com.quickbirdstudios:opencv Maven artifact (last published 2021-09-15,
    // whose prebuilt libopencv_java4.so fails to dlopen on modern Android — missing Bionic libc
    // symbol __sfp_handle_exceptions). The build script drops its output directly here: the native
    // lib under opencv/libs/, the Java bindings source under opencv/java/.
    sourceSets {
        named("main") {
            jniLibs.directories += "opencv/libs"
            java.directories += "opencv/java"
        }
    }
}

// Builds OpenCV from source before compiling this module, when what it is made from or its output has
// changed — mirrors vox-commander's autoCompileWhisper task for the exact same reason (a native
// dependency this repo builds itself rather than trusting a stale prebuilt).
val autoCompileOpenCv = tasks.register<Exec>("autoCompileOpenCv") {
    group = "build"
    description = "Builds OpenCV (core, imgproc, imgcodecs; arm64-v8a) from source if not already built."
    // Must run under bash, not sh — CI runners' /bin/sh is dash, which doesn't support the
    // script's "set -o pipefail" and fails immediately with "Illegal option -o pipefail".
    commandLine("bash", "${project.rootDir}/scripts/vox", "native", "opencv")
    // The stamp names what decides OpenCV's output: the submodule's commit, the build script and the
    // NDK. The script leaves it in the output it builds, beside a list of the files.
    val stamp = providers.exec {
        commandLine("bash", "${project.rootDir}/scripts/vox", "native", "opencv-stamp")
    }.standardOutput.asText
    inputs.property("stamp", stamp)
    // Every run copies libonnxruntime.so out of this artifact, which it looks for in Gradle's cache.
    inputs.files(configurations.detachedConfiguration(dependencies.create("${libs.onnxruntime.android.get()}@aar")))
    val root = project.rootDir
    val module = file("opencv")
    outputs.dir(module)
    // The same libraries go into vox-vision's source set, whose build file makes the tasks that read
    // it depend on this one.
    val app = root.resolve("vox-vision/src/main/jniLibs/arm64-v8a")
    outputs.dir(app)
    // A file that was there before the task first ran is no output of the task to Gradle, which then
    // does not miss it. A run without the submodule takes output of any stamp, and Gradle keeps the
    // stamp it was asked for. So the output's own stamp and list decide as well.
    outputs.upToDateWhen {
        val built = module.resolve(".built-commit")
        val files = module.resolve(".built-files")
        built.isFile && built.readText() == stamp.get() &&
            files.isFile && files.readLines().all { root.resolve(it).isFile } &&
            app.resolve("libonnxruntime.so").isFile
    }
}

tasks.named("preBuild") {
    dependsOn(autoCompileOpenCv)
}

dependencies {
    implementation(libs.onnxruntime.android)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
}

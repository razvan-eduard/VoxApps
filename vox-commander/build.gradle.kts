import com.android.build.api.variant.BuildConfigField
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    id("voxapps.dlc-libs")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.cyclonedx)
}

/*
 * How much of the native payload leaves the APK — see `voxDlc` in gradle.properties.
 *
 * One source for two decisions that must agree: whether the release strips these libs out, and
 * whether the app downloads them at first launch. Split across a build script and a Kotlin
 * constant, they drift into an APK missing libs nothing fetches, or an APK carrying libs it
 * downloads again anyway.
 *
 * Whisper is unaffected. A release leaves it out in both modes: only Whisper STT needs it, and a
 * Vosk or cloud user never does.
 */
val dlcMode = (project.findProperty("voxDlc") as String?) ?: "minimal"
require(dlcMode in setOf("minimal", "full")) { "voxDlc must be 'minimal' or 'full', got '$dlcMode'" }

/** Drops the native compiles for a build that only needs to know whether the Kotlin compiles.
 *  Declared here because both the preBuild wiring and the digest tasks consult it, and the digest
 *  tasks are registered earlier in this file. */
val skipNativePrep = providers.gradleProperty("voxSkipNativePrep").isPresent

/**
 * Built into src/main/jniLibs; fetched on demand by WhisperEngineManager.
 *
 * Two libraries, not six. The CMake build links ggml statically (BUILD_SHARED_LIBS OFF in
 * src/main/cpp/CMakeLists.txt), so libwhisper.so defines every ggml symbol it uses and declares no
 * DT_NEEDED on a ggml library — there is no separate libggml*.so for it to bind to. libomp.so is
 * its one real shared dependency.
 */
val whisperLibs = listOf(
    "libwhisper.so",
    "libomp.so"
)

/**
 * Inside the APK in `minimal`; published as release assets and fetched at first launch in `full`.
 * Must stay in step with NativeLibManager.libs, which is the list the app tries to download.
 */
val dlcLibs = listOf(
    "libonnxruntime.so",
    "libvosk.so",
    "libsherpa-onnx-jni.so"
)

/**
 * Built into src/main/jniLibs by scripts/check_llama.sh. Inside the APK in `minimal`; left out of a
 * `full` release, where LlamaEngineManager fetches it on demand.
 * One library: ggml is linked statically (BUILD_SHARED_LIBS OFF in src/main/cpp/llama-build) and
 * OpenMP is compiled out, so libllama.so has no non-platform DT_NEEDED at all.
 * Must stay in step with LlamaEngineManager.LLAMA_LIBS, publish_llama_libs.sh and
 * check_llama_published.sh.
 */
val llamaLibs = listOf(
    "libllama.so"
)

/**
 * sherpa-onnx ships three native entry points; only libsherpa-onnx-jni.so is ever loaded (its Java
 * bindings load "sherpa-onnx-jni" by name, and its only external NEEDED lib is libonnxruntime.so).
 * The other two are dead weight — dropped from every release build, never published, never
 * downloaded.
 */
val unusedSherpaLibs = listOf("libsherpa-onnx-c-api.so", "libsherpa-onnx-cxx-api.so")

/**
 * Two artifacts put a libonnxruntime.so at this path: sherpa-onnx's own AAR, built by the sherpa
 * project, and onnxruntime-android, Microsoft's. They are different binaries, not two copies of
 * one. A pickFirst packs the copy that AGP merges first, which is sherpa's, and collectDlcLibs
 * stages sherpa's for a `full` release, by the artifact named below. libsherpa-onnx-jni.so and the
 * JNI bridge of onnxruntime-android both resolve their symbols against that one file, so the two
 * artifacts have to carry the same version of ONNX Runtime (see core/wakeword/build.gradle.kts).
 */
val onnxRuntimePath = "lib/arm64-v8a/libonnxruntime.so"
val onnxRuntimeArtifact = "sherpa-onnx"


android {
    namespace = "com.voxapps.commander"

    defaultConfig {
        applicationId = "com.voxapps.commander"
        minSdk = 29
        targetSdk = 36
        versionCode = 37
        versionName = "0.36-beta"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        ndk {
            abiFilters.addAll(listOf("arm64-v8a"))
        }
    }

    buildTypes {
        // Native packaging is NOT configured here — see the androidComponents block below the
        // android {} block for why a `packaging {}` inside a build type does not do what it reads
        // like.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    lint {
        disable += "UnprotectedBroadcastReceiver"
    }
    buildFeatures {
        compose = true
        // NativeLibManager builds its DLC download URL from BuildConfig.VERSION_NAME — a
        // compile-time constant that can't disagree with the running build.
        buildConfig = true
    }

    defaultConfig {
        // Read by NativeLibManager, so the runtime cannot disagree with how the APK was packaged.
        // A variant that packs dlcLibs in `full` too sets its own value, in the androidComponents
        // block below.
        buildConfigField("String", "DLC_MODE", "\"$dlcMode\"")
    }
    
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            pickFirsts += "META-INF/jpms.args"
        }
        jniLibs {
            // Forces native libraries to be extracted to nativeLibraryDir as real files on install.
            // Load-bearing: WhisperEngineManager.isWhisperAvailable() and AppStateManager's
            // diagnostics probe File(nativeLibraryDir, name) — under the default (false) the
            // libraries are mapped straight out of the APK and never exist as files there, so both
            // probes report missing for libraries that are present and loadable.
            useLegacyPackaging = true
            // This app ships arm64-v8a only (see abiFilters). mergeNativeLibs still processes every
            // other ABI, where onnxruntime-android and sherpa-onnx collide on the same path and fail
            // the build outright — for libraries that would then be dropped anyway. Excluding them
            // here removes the collision and the wasted work, and is variant-independent, so this
            // one belongs at the android level rather than in the per-variant block below. The NDK
            // has no strip tool for armeabi, mips and mips64: AGP would log a library of theirs as
            // not stripped.
            excludes += setOf(
                "lib/armeabi/**",
                "lib/armeabi-v7a/**",
                "lib/mips/**",
                "lib/mips64/**",
                "lib/x86/**",
                "lib/x86_64/**"
            )
        }
    }
    androidResources {
        noCompress += ".onnx"
    }
}

/*
 * Which native libraries each variant packages.
 *
 * This is here, and not in the `buildTypes` blocks, because a `packaging {}` written inside a build
 * type is not scoped to that build type. A build type has no block of that name, so the call
 * reaches the one of `android {}`, which AGP applies to every variant: an exclude added to the
 * release block alone also removes the file from mergeDebugNativeLibs' output. Only the variant API
 * below scopes for real.
 *
 * A variant that packs libonnxruntime.so needs a pickFirst, because two artifacts provide that
 * path. A pickFirst for a path silently beats an exclude for the same path, so one that also
 * reached a `full` release would keep the library in its APK, although the app downloads it.
 *
 * AGP applies the excludes where it merges the libraries, ahead of both the APK and the bundle, so
 * the two leave out the same files.
 */
androidComponents {
    onVariants { variant ->
        val jniLibs = variant.packaging.jniLibs
        if (variant.buildType == "release") {
            // A release leaves Whisper out in both modes, and the app fetches it on demand: it is
            // an optional engine, and the F-Droid trust story for an explicit "download this extra
            // engine" action is defensible in a way a silent core download is not.
            jniLibs.excludes.addAll(whisperLibs.map { "lib/arm64-v8a/$it" })
            // Never loaded in any mode (see unusedSherpaLibs), so every release drops them.
            jniLibs.excludes.addAll(unusedSherpaLibs.map { "lib/arm64-v8a/$it" })
            if (dlcMode == "full") {
                // The lean variant: the local LLM runtime rides out to a release asset and the app
                // fetches it on first use, keeping the APK small for a direct-download channel.
                jniLibs.excludes.addAll(llamaLibs.map { "lib/arm64-v8a/$it" })
                // Excluding a path drops every artifact's copy of it, so the two libonnxruntime.so
                // sources cannot collide here and no pickFirst is needed.
                jniLibs.excludes.addAll(dlcLibs.map { "lib/arm64-v8a/$it" })
            } else {
                // The default: the LLM runtime is compiled from source into the APK. That costs APK
                // size and buys an offline-ready engine: LlamaEngineManager finds the library in
                // nativeLibraryDir, so a load starts without a download. When the packed library
                // does not load, LocalLlmInterpreter falls back to a downloaded one, which it
                // fetches from the llama-libs release on an unmetered connection.
                jniLibs.pickFirsts.add(onnxRuntimePath)
            }
        } else {
            // Debug keeps everything, so the two sources still collide and still need resolving.
            jniLibs.pickFirsts.add(onnxRuntimePath)
            // For the same reason it reports the mode under which the app loads these libraries from
            // the APK instead of downloading them.
            variant.buildConfigFields?.put(
                "DLC_MODE", BuildConfigField("String", "\"minimal\"", null)
            )
        }

        // Unconditional for release, unlike the DLC digests, which voxapps.dlc-libs adds in `full`
        // alone: the Whisper libraries are excluded from every release build in both modes, so every
        // release downloads them and every release needs something to check them against.
        //
        // Debug gets them too when the libraries are on disk as Gradle configures the build —
        // without the assets a sideloaded debug APK falls back to the floating `whisper-libs` tag
        // and unverified downloads. Gated on presence because a checkout without the compiled
        // libraries (CI's -PvoxSkipNativePrep builds) must still assemble; its debug APK then
        // records nothing.
        val whisperLibsOnDisk = whisperLibs.all {
            File(projectDir, "src/main/jniLibs/arm64-v8a/$it").exists()
        }
        if (variant.buildType == "release" || whisperLibsOnDisk) {
            variant.sources.assets?.addGeneratedSourceDirectory(hashWhisperLibs, HashEngineLibs::assetsDir)
        }

        // Same rule for llama: every release records the build pin and the digests, in both modes.
        // Its app downloads libllama.so by that pin and checks it against them: in `full` since the
        // APK has none, in `minimal` to replace a packed one that does not load. The release
        // workflow looks for llama-libs.sha256 and llama-libs.commit in the APK of either mode.
        // Debug records them when the compiled library is on disk as Gradle configures the build.
        val llamaLibsOnDisk = llamaLibs.all {
            File(projectDir, "src/main/jniLibs/arm64-v8a/$it").exists()
        }
        if (variant.buildType == "release" || llamaLibsOnDisk) {
            variant.sources.assets?.addGeneratedSourceDirectory(hashLlamaLibs, HashEngineLibs::assetsDir)
        }
    }
}

tasks.named<StageDlcLibs>("collectDlcLibs") {
    // The resolved dependencies are the same artifacts AGP itself packages from, which is why the
    // staged files cannot drift from what the app expects to download. Resolved lazily; `isLenient`
    // because this view only asks for the JNI artifacts and should not fail on dependencies that
    // have none.
    jniDirs.from(
        configurations.getByName("releaseRuntimeClasspath").incoming.artifactView {
            isLenient = true
            attributes { attribute(Attribute.of("artifactType", String::class.java), "android-jni") }
        }.files
    )
    libs.set(dlcLibs)
    preferredArtifact.set(mapOf("libonnxruntime.so" to onnxRuntimeArtifact))
    ifMissing.set("among the resolved dependencies — cannot publish it as a DLC asset.")
}

/*
 * Records what an engine's libraries should hash to, for the app to check what it downloads.
 * Registered once for Whisper and once for llama.
 *
 * Same reasoning as the DLC digests of voxapps.dlc-libs: the file lands in the APK, so the APK's
 * signature covers it, and a digest served from the release the library came from would prove
 * nothing.
 *
 * The digests are those of the release that the build pin names, read while the APK is built: that
 * release is what an install downloads. Where it gives no digest for a library, the compiled file
 * in src/main/jniLibs is hashed, and without one the build fails.
 */
abstract class HashEngineLibs : DefaultTask() {

    @get:javax.inject.Inject
    abstract val execOps: org.gradle.process.ExecOperations

    @get:InputFiles
    abstract val libFiles: ConfigurableFileCollection

    @get:Input
    abstract val libs: ListProperty<String>

    /**
     * The build pin of the engine: a hash over the sources and the build configuration its library
     * is compiled from (scripts/lib/build_pin.sh).
     *
     * Written into the APK because it is what names the release the app downloads from. A single
     * reused tag would mean the app asking for "whatever is published now" — an address with no
     * version in it, which is how an install ends up running a different build from the one its APK
     * was compiled against.
     */
    @get:Input
    abstract val engineCommit: Property<String>

    /** Release tag prefix ("whisper-libs" / "llama-libs"); the tag asked is "<prefix>-<sha12>". */
    @get:Input
    abstract val tagPrefix: Property<String>

    /** Asset file names this task writes ("whisper-libs.sha256" / "whisper-libs.commit", etc). */
    @get:Input
    abstract val digestAssetName: Property<String>

    @get:Input
    abstract val commitAssetName: Property<String>

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    /**
     * The digests GitHub records for the published release's assets, or null when the release does
     * not exist or gh cannot ask for it, offline or without a login. Where Gradle finds no gh, the
     * call throws and the build fails.
     *
     * The published release is what an install downloads, and it is not this machine's compile:
     * whisper.cpp does not build reproducibly across toolchains, so hashing the locally built
     * libraries writes digests that describe a binary nobody will ever be served. The install then
     * verifies a correct download against them, fails, and Whisper cannot be enabled — an APK that
     * builds, passes every gate that doesn't look, and breaks only on a user's phone.
     */
    private fun publishedDigests(tag: String): Map<String, String>? {
        val out = ByteArrayOutputStream()
        val result = execOps.exec {
            commandLine(
                "gh", "release", "view", tag,
                "--json", "assets",
                "--jq", ".assets[] | \"\\(.digest)  \\(.name)\""
            )
            standardOutput = out
            errorOutput = ByteArrayOutputStream()
            isIgnoreExitValue = true
        }
        if (result.exitValue != 0) return null
        return out.toString().lineSequence()
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size == 2 && parts[0].startsWith("sha256:"))
                    parts[1] to parts[0].removePrefix("sha256:")
                else null
            }.toMap().ifEmpty { null }
    }

    @TaskAction
    fun record() {
        val assets = assetsDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val available = libFiles.files.filter { it.isFile }
        val digests = StringBuilder()

        val commit = engineCommit.get().trim()
        require(commit.length >= 12) { "Cannot resolve the ${tagPrefix.get()} source commit; got '$commit'." }
        File(assets, commitAssetName.get()).writeText(commit + "\n")

        val published = publishedDigests("${tagPrefix.get()}-${commit.take(12)}")

        for (lib in libs.get()) {
            val fromRelease = published?.get(lib)
            val hex: String
            if (fromRelease != null) {
                hex = fromRelease.lowercase()
                logger.lifecycle("${tagPrefix.get()} digest ${hex.take(12)}… $lib (published release)")
            } else {
                // No digest from a release of this pin: none is published, as in a checkout
                // mid-bump, or gh could not ask, offline or without a login. The local compile is
                // all there is to describe; an install of THIS build that downloads the
                // (differently built) published set would fail verification, which is why the
                // release workflow's whisper-published gate refuses to publish in that state.
                val source = available.firstOrNull { it.name == lib }
                    ?: throw GradleException(
                        "$lib is missing from src/main/jniLibs and ${tagPrefix.get()}-${commit.take(12)} " +
                            "is not published — nothing exists to record a digest of."
                    )
                val digest = MessageDigest.getInstance("SHA-256")
                source.inputStream().use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                hex = digest.digest().joinToString("") { "%02x".format(it) }
                logger.lifecycle(
                    "${tagPrefix.get()} digest ${hex.take(12)}… $lib (LOCAL build — no published release for this pin)"
                )
            }
            digests.append(hex).append("  ").append(lib).append('\n')
        }
        File(assets, digestAssetName.get()).writeText(digests.toString())
    }
}

val hashWhisperLibs = tasks.register<HashEngineLibs>("recordWhisperDigests") {
    group = "build"
    description = "Record the published Whisper libraries' SHA-256 digests for the APK to verify downloads against."
    // The published digests are a network answer Gradle cannot track as an input, and a stale cached
    // set is exactly the defect this task exists to prevent. It costs two API calls; always run it.
    outputs.upToDateWhen { false }
    // By name: autoCompileWhisper is registered further down this file. The local libraries are the
    // fallback when no release exists for the pin, so they must exist before this runs — except
    // under -PvoxSkipNativePrep, which exists precisely to answer a question that does not need
    // them. Without this guard the flag would not skip the compile in a build that packs the
    // digests, a release or a debug build with the libraries on disk: this task writes them and
    // would drag the compile back in behind it.
    if (!skipNativePrep) dependsOn("autoCompileWhisper")
    // The whisper build pin, which is the same value publish_whisper_libs.sh names the release
    // after — one script owns the computation so recorder and publisher can never derive different
    // addresses for the same tree. providers.exec rather than a bare command so the configuration
    // cache can track it instead of being invalidated by it.
    engineCommit.set(
        providers.exec {
            commandLine("bash", rootDir.resolve("scripts/vox").absolutePath, "native", "whisper-pin")
        }.standardOutput.asText.map { it.trim() }
    )
    tagPrefix.set("whisper-libs")
    digestAssetName.set("whisper-libs.sha256")
    commitAssetName.set("whisper-libs.commit")
    // The files themselves, not the directory: a directory added to a file collection stays a
    // directory, and every entry would then be filtered out as "not a file".
    libFiles.from(whisperLibs.map { layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/$it") })
    libs.set(whisperLibs)
    assetsDir.set(layout.buildDirectory.dir("generated/whisperDigests"))
}

val hashLlamaLibs = tasks.register<HashEngineLibs>("recordLlamaDigests") {
    group = "build"
    description = "Record the published llama libraries' SHA-256 digests for the APK to verify downloads against."
    outputs.upToDateWhen { false }
    if (!skipNativePrep) dependsOn("autoCompileLlama")
    // The build fingerprint, not the submodule gitlink: libllama.so is submodule + JNI bridge +
    // CMake config + OpenCL shim, and the published tag must move when any of them does. One script
    // owns the computation so this task, the publish script, and the release gate can never derive
    // different addresses for the same tree.
    engineCommit.set(
        providers.exec {
            commandLine("bash", rootDir.resolve("scripts/vox").absolutePath, "native", "llama-pin")
        }.standardOutput.asText.map { it.trim() }
    )
    tagPrefix.set("llama-libs")
    digestAssetName.set("llama-libs.sha256")
    commitAssetName.set("llama-libs.commit")
    libFiles.from(llamaLibs.map { layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/$it") })
    libs.set(llamaLibs)
    assetsDir.set(layout.buildDirectory.dir("generated/llamaDigests"))
}

dependencies {
    implementation(project(":core:onboarding"))
    implementation(project(":core:design"))
    implementation(project(":core:apppicker"))
    implementation(project(":core:location"))
    implementation(project(":core:backup"))
    implementation(project(":core:ipc"))
    implementation(project(":core:identity"))
    implementation(project(":core:i18n"))
    implementation(project(":core:logging"))
    implementation(project(":core:nativelibs"))
    implementation(project(":core:services"))
    implementation(project(":core:preferences"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Retrofit & OkHttp
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    // Security, Navigation, JSON
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.gson)

    // Generic LLM hook background work (survives OEM/Doze restrictions a plain Service doesn't)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.vosk.android)
    // LiteRT-LM: the second on-device LLM backend, behind the Google on-device consent toggle
    implementation(libs.litertlm.android)
    implementation(libs.jsoup)
    implementation(libs.androidx.media)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.reorderable)
    // Chrome Custom Tabs for Spotify dashboard setup
    implementation("androidx.browser:browser:1.10.0")
    // Spotify App Remote SDK (local AAR)
    implementation(files("libs/spotify-app-remote.aar"))
    // Porcupine Wake Word Engine (Picovoice)
    implementation("ai.picovoice:porcupine-android:4.0.2")
    // OpenWakeWord (fully open-source, ONNX-based wake word detection) — local fork with an RMS
    // silence gate patch (see core/wakeword/NOTICE); pristine upstream kept at
    // vendor/openwakeword-android-kt for sync (scripts/check_openwakeword_version.sh).
    // vox-commander's own source never imports ai.onnxruntime.* directly, so onnxruntime-android
    // is not declared here. core:wakeword declares it, in the version that sherpa-onnx bundles (see
    // core/wakeword/build.gradle.kts for why the two must match). A higher version declared here
    // would win the resolution and break that match.
    implementation(project(":core:wakeword"))
    implementation(project(":core:audio"))
    // Piper TTS via sherpa-onnx (on-device neural TTS)
    implementation("com.github.k2-fsa:sherpa-onnx:v1.13.4")
    // Apache Commons Compress for .tar.bz2 extraction (Piper voice models)
    implementation("org.apache.commons:commons-compress:1.28.0")
    // NewPipe Extractor — YouTube search & video URL parsing.
    // JitPack coordinate — version pinned in gradle/libs.versions.toml, checked weekly
    // by scripts/check_newpipe_extractor_version.sh / .github/workflows/sync-newpipe-extractor.yml.
    implementation(libs.newpipe.extractor)
    // ProcessPhoenix — reliable app restart (handles process kill + relaunch)
    implementation("com.jakewharton:process-phoenix:3.0.0")
    // Home-screen widget (Jetpack Glance — current best practice over raw RemoteViews/AppWidgetProvider).
    // GlanceTheme itself lives in the base :glance artifact (a transitive dep of glance-appwidget),
    // already gets Material You dynamic color for free — no separate glance-material3 dependency needed.
    implementation(libs.androidx.glance.appwidget)

    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    // Reflection-based contract tests (GsonDtoContractTest, CommanderExportHandlerTest) use
    // kotlin.reflect.full, so kotlin-reflect is declared here and not left to whichever dependency
    // brings it along.
    testImplementation(libs.kotlin.reflect)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("app.cash.turbine:turbine:1.2.1")
    // Real org.json for JVM unit tests — the android.jar stub throws "Stub!",
    // which blocks testing code that parses JSON via org.json (e.g. TextNormalizer, WakeWordProfile).
    testImplementation("org.json:json:20260719")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Runs the Whisper bash script.
val autoCompileWhisper = tasks.register<Exec>("autoCompileWhisper") {
    group = "build"
    description = "Check whisper.cpp upstream and rebuild through CMake when it is stale."
    
    commandLine("bash", "${project.rootDir}/scripts/vox", "native", "whisper")
}

// Runs the llama bash script.
val autoCompileLlama = tasks.register<Exec>("autoCompileLlama") {
    group = "build"
    description = "Check llama.cpp upstream and rebuild through CMake when it is stale."

    commandLine("bash", "${project.rootDir}/scripts/vox", "native", "llama")
}

// Checks the published Vosk version.
val autoCheckVosk = tasks.register<Exec>("autoCheckVosk") {
    group = "verification"
    description = "Check whether a newer Vosk has been published on Maven Central."

    // bash, not sh: scripts/vox is a bash script (it uses `source` and BASH_SOURCE), and on Ubuntu
    // sh is dash, which has neither.
    commandLine("bash", "${project.rootDir}/scripts/vox", "check", "vosk")
}

// Checks the published NewPipeExtractor version.
val autoCheckNewPipeExtractor = tasks.register<Exec>("autoCheckNewPipeExtractor") {
    group = "verification"
    description = "Check whether a newer NewPipeExtractor has been published on JitPack."

    // bash, not sh: see autoCheckVosk.
    commandLine("bash", "${project.rootDir}/scripts/vox", "check", "newpipe-extractor")
}

// Checks whether the local OpenWakeWord fork (core/wakeword) has fallen behind upstream's tags.
val autoCheckOpenWakeWord = tasks.register<Exec>("autoCheckOpenWakeWord") {
    group = "verification"
    description = "Check whether the OpenWakeWord submodule has fallen behind a newer upstream tag."

    // bash, not sh: see autoCheckVosk.
    commandLine("bash", "${project.rootDir}/scripts/vox", "check", "openwakeword")
}

// The folder of schemas published for this app, copied whole into the assets at build time, so a
// schema added to the folder ships without an edit here. The task is a Sync, so a schema that
// leaves the folder leaves the assets too.
val copyShippedSchemas = tasks.register<Sync>("copyShippedSchemas") {
    group = "build"
    description = "Syncs src/main/assets/schemas/ with this app's schemas and the signed manifest"
    from("${project.rootDir}/remote-schemas/commander") { include("*.json") }
    // The signed manifest travels with the app so a *fresh* install has a rollback floor. Without
    // it lastSerial starts at zero and a first launch would accept any old, validly-signed manifest
    // — rollback protection would only ever protect installs that had already seen something newer.
    from("${project.rootDir}/remote-schemas") { include("manifest.json") }
    into("${projectDir}/src/main/assets/schemas")
    // To Gradle, a file that something else puts into an output folder is no change, so the task runs
    // in every build.
    outputs.upToDateWhen { false }
}

// One command for "has anything upstream moved?", across every upstream that
// scripts/check_upstream.sh lists — not just the ones checked above. The sync workflows call the
// same scripts, all but docquad's, which has no workflow.
//
//     ./gradlew :vox-commander:checkUpstream
//
// On demand only, for the reason spelled out below.
tasks.register<Exec>("checkUpstream") {
    group = "verification"
    description = "Ask each upstream that scripts/check_upstream.sh lists whether it has moved."
    commandLine("bash", "${project.rootDir}/scripts/vox", "check")
}

// The autoCheck* tasks above are deliberately NOT wired into preBuild.
//
// "A newer Vosk exists" is a maintenance fact, not a build fact, and it already has a home: a
// weekly sync-*.yml workflow for each of these upstreams opens a PR when it actually moves. In
// preBuild the tasks would add network round-trips to every build and make a build behave
// differently offline.
//
// They run on demand, which is how a maintenance task should be reached:
//     ./gradlew :vox-commander:autoCheckVosk
//     ./scripts/check_openwakeword_version.sh

// `assembleRelease` produces the APK that ships: the release workflow runs the same task and adds
// no packaging step of its own. AGP does the packaging (see the androidComponents block), in both
// modes, for the APK and the bundle alike, so a locally built `full` release exercises the same DLC
// download path on a device as the published one.
//
//     ./gradlew :vox-commander:assembleRelease -PvoxDlc=full
//
// Set RELEASE_KEYSTORE_PATH and RELEASE_KEYSTORE_PASSWORD and Gradle signs it; leave them unset and
// it is left unsigned.

tasks.named("preBuild") {
    // The native compiles belong here: unlike the checks, they produce build output — the .so files
    // of Whisper and llama in src/main/jniLibs. `-PvoxSkipNativePrep` drops them for a verification
    // build that only needs to know whether the Kotlin compiles, and would otherwise need the
    // submodules, the NDK and CMake to reach the same answer.
    if (!skipNativePrep) {
        dependsOn(autoCompileWhisper)
        dependsOn(autoCompileLlama)
    }
    // Not optional anywhere: the shipped schemas are generated into assets, and the tests that
    // check code against them read the generated copy.
    dependsOn(copyShippedSchemas)
}

// The view models launch coroutines in viewModelScope, which is not tied to a test's own TestScope.
// Such a coroutine can be in flight when the test's @After tears down Dispatchers.Main, resume
// during a DIFFERENT test class that shares the JVM, and surface there as
// "UncaughtExceptionsBeforeTest" on an unrelated test. A fresh JVM per test class keeps it from
// reaching another class.
tasks.withType<Test> {
    forkEvery = 1
}

// Some tests read files the compiler never sees, so nothing else would make Gradle re-run them when
// those files change. The schemas are named at their source rather than in assets: assets/schemas is
// this build's own output, and a task cannot sensibly treat another task's output as its input.
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("${project.rootDir}/remote-schemas").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("src/main/assets/translations").withPathSensitivity(PathSensitivity.RELATIVE)
}

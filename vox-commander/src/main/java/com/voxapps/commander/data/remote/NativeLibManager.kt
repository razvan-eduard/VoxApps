package com.voxapps.commander.data.remote

import com.voxapps.commander.BuildConfig
import com.voxapps.nativelibs.NativeLibs

/**
 * Commander's always-needed native payload — every library the app may have to download, except
 * whisper's and llama.cpp's.
 *
 * None of these is optional at runtime: onnxruntime backs OpenWakeWord, vosk backs the Vosk
 * engines and sherpa Piper's synthesis. In `minimal` they ship inside the APK and none of them is
 * downloaded; a `full` release build leaves them out, and the splash screen downloads them when
 * they are missing.
 *
 * Whisper is not in this list: only Whisper STT needs it, so every release build leaves it out of
 * the APK and WhisperEngineManager fetches it on demand. The llama.cpp runtime ships inside the APK
 * in `minimal` too, and a `full` release build leaves it out for LlamaEngineManager to fetch when
 * the llama.cpp engine loads a model. Either manager downloads from the release named for the build
 * pin the APK records, a hash of the sources and build configuration the library is compiled from.
 *
 * Order matters: libsherpa-onnx-jni.so's only external NEEDED entry is libonnxruntime.so, so
 * onnxruntime loads first. libvosk.so is self-contained — only system libs — so its relative
 * position does not matter.
 */
object NativeLibManager : NativeLibs(
    tagPrefix = "commander",
    versionName = BuildConfig.VERSION_NAME,
    libs = listOf(
        "libonnxruntime.so",
        "libvosk.so",
        "libsherpa-onnx-jni.so"
    ),
    bundled = BuildConfig.DLC_MODE == "minimal"
)

package com.voxapps.vision.data

import com.voxapps.nativelibs.NativeLibs
import com.voxapps.vision.BuildConfig

/**
 * Vision's native payload: ONNX Runtime and the OpenCV set the OCR pipeline links against.
 *
 * Everything here is what this app *is* — there is no Vision without OCR — so in `minimal` these
 * ship inside the APK and none of them is fetched at launch. A release build in `full` keeps them
 * out and downloads them on the splash; a debug build packs them in both modes.
 *
 * Order matters: [NativeLibs.loadAll] uses System.load() for fetched files, which needs each
 * dependency loaded first. The chain, from the NEEDED entries that `readelf -d` lists:
 * core → flann → geometry → imgproc → imgcodecs → {features, stereo} → java5.
 * java5's own NEEDED entries list features/stereo directly, which is easy to miss because nothing in
 * this app calls their APIs.
 */
object NativeLibManager : NativeLibs(
    tagPrefix = "vision",
    versionName = BuildConfig.VERSION_NAME,
    libs = listOf(
        "libonnxruntime.so",
        "libopencv_core.so",
        "libopencv_flann.so",
        "libopencv_geometry.so",
        "libopencv_imgproc.so",
        "libopencv_imgcodecs.so",
        "libopencv_features.so",
        "libopencv_stereo.so",
        "libopencv_java5.so"
    ),
    bundled = BuildConfig.DLC_MODE == "minimal"
)

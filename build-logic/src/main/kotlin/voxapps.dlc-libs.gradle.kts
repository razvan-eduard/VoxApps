import com.android.build.api.variant.ApplicationAndroidComponentsExtension

// For an app whose `minimal` mode (`voxDlc` in gradle.properties) leaves native libraries out of the
// release APK. Applied beside voxapps.android by those apps alone, so no other module has the task.
// The app configures collectDlcLibs with its libraries and the place they come from.

val stageDlcLibs = tasks.register<StageDlcLibs>("collectDlcLibs") {
    group = "build"
    description = "Stage the minimal-mode DLC native libs and record their digests for the APK."
    stagingDir.set(layout.buildDirectory.dir("dlc-libs"))
    assetsDir.set(layout.buildDirectory.dir("generated/dlcDigests"))
}

extensions.configure<ApplicationAndroidComponentsExtension> {
    onVariants { variant ->
        // In `minimal` the digests of the libraries this build will download go into the APK, where
        // the APK's own signature covers them. That is what makes them worth checking: a digest fetched
        // from the same place as the library proves nothing, because whoever can serve one can serve
        // the other. Wiring them as a generated asset also makes packaging depend on the staging
        // task, so `assembleRelease` produces both the APK and the files to upload beside it.
        //
        // The mode is read from the project, as the app reads it for its packaging excludes, so both
        // see one value wherever it is set, a module's own gradle.properties included.
        if (findProperty("voxDlc") == "minimal" && variant.buildType == "release") {
            variant.sources.assets?.addGeneratedSourceDirectory(stageDlcLibs, StageDlcLibs::assetsDir)
        }
    }
}

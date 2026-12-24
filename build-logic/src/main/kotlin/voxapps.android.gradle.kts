import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import org.cyclonedx.gradle.CyclonedxDirectTask

// Settings shared by the Android modules that apply this plugin, application or library. Applied
// after the Android plugin, whose `android` extension it configures.

// The NDK that strips the packed libraries is the one the native scripts compile with unless VOX_NDK
// names another: both read the `ndk` version of the applying build's catalogue. An absent NDK leaves
// the libraries unstripped and does not fail the build.
val ndkPin: String = the<VersionCatalogsExtension>().named("libs").findVersion("ndk")
    .orElseThrow {
        GradleException("gradle/libs.versions.toml has no `ndk` version; every Android module takes its ndkVersion from it")
    }
    .requiredVersion

extensions.configure<CommonExtension> {
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    ndkVersion = ndkPin
}

// An application signs its release build from the keystore at RELEASE_KEYSTORE_PATH, opened with
// RELEASE_KEYSTORE_PASSWORD; the release workflows set both. Without a path there is no signing
// config and the release APK is unsigned. A library is never signed and gets no config.
extensions.findByType<ApplicationExtension>()?.apply {
    val keystorePath = System.getenv("RELEASE_KEYSTORE_PATH")
    if (keystorePath != null) {
        signingConfigs {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                // One key for every app: their signature-level permissions
                // (com.voxapps.vox.permission.*) and the first-party check
                // (PackageManager.checkSignatures()) compare the installed apps' certificates. An
                // installed app updates only from an APK signed by the same certificate.
                keyAlias = "vox-apps"
                keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                // Stated, because AGP by itself signs with v2 alone. v1 is JAR signing, which Android
                // needs only below API 24; minSdk is 29.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
        buildTypes {
            release {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

// Every app ships its translations as assets, and its TranslationParityTest reads them from the source
// folder. No compiler sees those files, so without this a change to one leaves the tests up to date. A
// module whose tests read other files of that kind declares them in its own build file.
pluginManager.withPlugin("com.android.application") {
    tasks.withType<Test>().configureEach {
        inputs.dir("src/main/assets/translations").withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

// The CycloneDX report of an app is the SBOM of its release (scripts/generate_sbom.sh), so it covers
// what the release APK links. Without this it covers every configuration that Gradle can resolve: those
// of the tests, of the debug build and of the build's own tools too.
pluginManager.withPlugin("org.cyclonedx.bom") {
    tasks.withType<CyclonedxDirectTask>().configureEach {
        includeConfigs.set(listOf("releaseRuntimeClasspath"))
        // The plugin leaves out a module that Gradle cannot resolve, and gives no hash for one whose
        // file Gradle cannot fetch. With the files of the modules as an input, the task fails in both
        // cases and names the module. The view is without the project modules, which are built here.
        inputs.files(configurations.named("releaseRuntimeClasspath").map { classpath ->
            classpath.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.files
        })
    }
}

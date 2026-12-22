import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension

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

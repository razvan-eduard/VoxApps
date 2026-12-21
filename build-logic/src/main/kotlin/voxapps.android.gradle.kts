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

import com.android.build.api.dsl.CommonExtension

// Settings shared by the Android modules that apply this plugin, application or library. Applied
// after the Android plugin, whose `android` extension it configures.
extensions.configure<CommonExtension> {
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
}

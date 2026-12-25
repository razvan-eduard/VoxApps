plugins {
    alias(libs.plugins.android.library)
    id("voxapps.android")
}

android {
    namespace = "com.voxapps.nativelibs"

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":core:identity"))
    implementation(project(":core:logging"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
}

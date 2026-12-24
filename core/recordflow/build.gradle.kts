plugins {
    alias(libs.plugins.android.library)
    id("voxapps.android")
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.voxapps.recordflow"

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core:logging"))
    // The card that configures a flow is drawn with the same section card every settings screen uses.
    implementation(project(":core:design"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.foundation:foundation")

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

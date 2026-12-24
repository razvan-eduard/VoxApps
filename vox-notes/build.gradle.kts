plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.cyclonedx)
}

android {
    namespace = "com.voxapps.notes"

    defaultConfig {
        applicationId = "com.voxapps.notes"
        minSdk = 29
        targetSdk = 36
        versionCode = 29
        versionName = "0.29"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            // material-icons-extended holds thousands of icon classes. R8 drops the ones that no code
            // uses; without it, every unused one ships in the APK.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.gson)
    implementation(project(":core:design"))
    implementation(project(":core:calendar"))
    implementation(project(":core:ipc"))
    implementation(project(":core:backup"))
    implementation(project(":core:attachments"))
    implementation(project(":core:applock"))
    implementation(project(":core:i18n"))
    implementation(project(":core:logging"))
    implementation(project(":core:widget"))
    implementation(project(":core:preferences"))
    implementation(project(":core:datahygiene"))
    implementation(project(":core:textmatch"))
    implementation(project(":core:recordflow"))
    implementation(project(":core:schema-annotations"))
    ksp(project(":core:schema-processor"))
    implementation(project(":core:onboarding"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.richeditor.compose)
    // Inline journal thumbnails in the note body (the attachments strip's own images ride
    // telephoto's internal coil; these are plain AsyncImages, so the dependency is direct).
    implementation(libs.coil.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Preferences (settings, note duplicates that wait for a review)
    implementation(libs.androidx.datastore.preferences)

    // Biometric read-gate (UI-level access gate; DB stays encrypted via Keystore passphrase).
    implementation(libs.androidx.biometric)
    // androidx.biometric transitively pulls an androidx.fragment whose "lower 16 bits only"
    // requestCode check crashes against the ActivityResultRegistry of the Compose stack when a
    // runtime permission is requested via registerForActivityResult. This version has no such check,
    // and it wins dependency resolution.
    implementation("androidx.fragment:fragment-ktx:1.9.1")

    // Room + KSP
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Encrypted-at-rest storage: SQLCipher for Room + Keystore-backed passphrase.
    // sqlcipher-android (new edition) ships 16 KB-page-aligned native libs (Play requirement).
    implementation("net.zetetic:sqlcipher-android:4.20.0")
    implementation("androidx.sqlite:sqlite:2.7.0")
    implementation(libs.androidx.security.crypto)

    // Scheduled jobs (category auto-merge, note dedup, daily refresh of the widget). The retry of
    // unanswered LLM requests runs on WorkManager too; its worker is in :core:ipc.
    implementation(libs.androidx.work.runtime.ktx)

    // Home-screen widget (Jetpack Glance — current best practice over raw RemoteViews/AppWidgetProvider).
    // GlanceTheme itself lives in the base :glance artifact (a transitive dep of glance-appwidget),
    // already gets Material You dynamic color for free — no separate glance-material3 dependency needed.
    implementation(libs.androidx.glance.appwidget)

    // --- Unit tests (JVM, mirror vox-commander) ---
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("app.cash.turbine:turbine:1.2.1")
    // org.json ships in android.jar at compile time; unit tests need the real implementation
    // (as in :core:ipc).
    testImplementation("org.json:json:20260719")
}

// The Gson keep-rule test reads proguard-rules.pro and VoxCommandReceiverManifestTest reads the
// manifest, so a change to either must invalidate the test task.
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/main/AndroidManifest.xml").withPathSensitivity(PathSensitivity.RELATIVE)
}

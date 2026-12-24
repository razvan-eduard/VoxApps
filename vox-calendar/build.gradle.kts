plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.cyclonedx)
}

android {
    // Distinct from applicationId on purpose — :core:calendar (a direct dependency below) already
    // owns the AGP namespace "com.voxapps.calendar"; reusing it here would generate a duplicate
    // com.voxapps.calendar.R class at dex-merge time.
    namespace = "com.voxapps.calendarapp"

    defaultConfig {
        applicationId = "com.voxapps.calendar"
        minSdk = 29
        targetSdk = 36
        versionCode = 32
        versionName = "0.32"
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
    implementation(project(":core:location"))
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
    implementation(project(":core:fieldmemory"))
    implementation(project(":core:textmatch"))
    implementation(project(":core:recordflow"))
    implementation(project(":core:schema-annotations"))
    ksp(project(":core:schema-processor"))
    implementation(project(":core:onboarding"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // Drag-to-reorder for the to-do list node timeline — same library/pattern as vox-commander's
    // FastMap Rules Manager (RulesManagerScreen.kt).
    implementation(libs.reorderable)

    // Home-screen widget (Jetpack Glance — current best practice over raw RemoteViews/AppWidgetProvider).
    // GlanceTheme itself lives in the base :glance artifact (a transitive dep of glance-appwidget),
    // already gets Material You dynamic color for free — no separate glance-material3 dependency needed.
    implementation(libs.androidx.glance.appwidget)

    // Preferences (settings + session timeout)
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

    // Scheduled jobs (sync of the subscribed calendars, daily reset of the routine to-do lists and
    // refresh of the widgets). The retry of unanswered LLM requests runs on WorkManager too; its
    // worker is in :core:ipc.
    implementation(libs.androidx.work.runtime.ktx)

    // Encrypted-at-rest storage: SQLCipher for Room + Keystore-backed passphrase.
    implementation("net.zetetic:sqlcipher-android:4.20.0")
    implementation("androidx.sqlite:sqlite:2.7.0")
    implementation(libs.androidx.security.crypto)

    // ICS import/export — pure-Java, few dependencies, Android-compatible.
    implementation("net.sf.biweekly:biweekly:0.6.8")

    // Subscribed-calendar sync — fetching a user-supplied .ics URL (see domain/subscription/
    // IcsUrlFetcher.kt). Already used elsewhere in the monorepo (e.g. vox-expenses'
    // ExchangeRateRepository), not a new HTTP stack to the ecosystem.
    implementation(libs.okhttp)

    // --- Unit tests (JVM, mirror vox-notes/vox-expenses) ---
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20260719")
    // Pure-JVM SQLite (no Android/Robolectric) — lets the migration tests run against a genuine SQLite
    // engine: Migration9to10SqlTest on the statements of the migration itself, Migration10to11SqlTest
    // on a copy that it keeps. Same "avoid Android-framework test doubles" spirit as org.json above.
    testImplementation("org.xerial:sqlite-jdbc:3.53.4.0")
}

// The Gson keep-rule test reads proguard-rules.pro, so a change there must invalidate the test task.
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
}

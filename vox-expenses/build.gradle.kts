plugins {
    alias(libs.plugins.android.application)
    id("voxapps.android")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.cyclonedx)
}

android {
    namespace = "com.voxapps.expenses"

    defaultConfig {
        applicationId = "com.voxapps.expenses"
        minSdk = 29
        targetSdk = 36
        versionCode = 56
        versionName = "0.56"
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
    implementation(project(":core:apppicker"))
    implementation(project(":core:location"))
    implementation(project(":core:backup"))
    implementation(project(":core:ipc"))
    implementation(project(":core:attachments"))
    implementation(project(":core:applock"))
    implementation(project(":core:i18n"))
    implementation(project(":core:logging"))
    implementation(project(":core:widget"))
    implementation(project(":core:services"))
    implementation(project(":core:preferences"))
    implementation(project(":core:datahygiene"))
    implementation(project(":core:docread"))
    implementation(project(":core:recordflow"))
    implementation(project(":core:fieldmemory"))
    implementation(project(":core:schema-annotations"))
    ksp(project(":core:schema-processor"))
    implementation(project(":core:suggestions"))
    implementation(project(":core:textmatch"))
    implementation(project(":core:onboarding"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // Preferences (settings, and state such as the captured expenses that wait for a review and the
    // cached exchange rates)
    implementation(libs.androidx.datastore.preferences)

    // Biometric read-gate (UI-level access gate; DB stays encrypted via Keystore passphrase).
    implementation(libs.androidx.biometric)
    // androidx.biometric:1.1.0 transitively pulls the ancient androidx.fragment:1.2.5, whose strict
    // "lower 16 bits only" requestCode check crashes against the modern ActivityResultRegistry
    // (androidx.activity, pulled in by the Compose stack) when requesting a runtime permission via
    // registerForActivityResult — force a current fragment version so it wins dependency resolution.
    implementation("androidx.fragment:fragment-ktx:1.9.1")

    // Room + KSP
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)
    ksp(libs.androidx.room.compiler)

    // Encrypted-at-rest storage: SQLCipher for Room + Keystore-backed passphrase.
    // sqlcipher-android (new edition) ships 16 KB-page-aligned native libs (Play requirement).
    implementation("net.zetetic:sqlcipher-android:4.20.0")
    implementation("androidx.sqlite:sqlite:2.7.0")
    implementation(libs.androidx.security.crypto)

    // Scheduled jobs (category auto-merge, expense dedup, spending-limit checks, recurring payments,
    // archive purge, daily refresh of the widget). The retry of unanswered LLM requests runs on
    // WorkManager too; its worker is in :core:ipc.
    implementation(libs.androidx.work.runtime.ktx)

    // Exchange-rate lookups (ExchangeRateRepository)
    implementation(libs.okhttp)

    // Home-screen widget (Jetpack Glance — current best practice over raw RemoteViews/AppWidgetProvider).
    // GlanceTheme itself lives in the base :glance artifact (a transitive dep of glance-appwidget),
    // already gets Material You dynamic color for free — no separate glance-material3 dependency needed.
    implementation(libs.androidx.glance.appwidget)

    // --- Unit tests (JVM, mirror vox-notes) ---
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20260719")
}

// The folder of schemas published for this app, copied whole into the assets at build time, so a
// schema added to the folder ships without an edit here. The task is a Sync, so a schema that
// leaves the folder leaves the assets too.
val copyShippedSchemas = tasks.register<Sync>("copyShippedSchemas") {
    group = "build"
    description = "Syncs src/main/assets/schemas/ with this app's schemas and the signed manifest"
    from("${project.rootDir}/remote-schemas/expenses") { include("*.json") }
    // The signed manifest travels with the app so a *fresh* install has a rollback floor. Without
    // it lastSerial starts at zero and a first launch would accept any old, validly-signed manifest
    // — rollback protection would only ever protect installs that had already seen something newer.
    from("${project.rootDir}/remote-schemas") { include("manifest.json") }
    into("${projectDir}/src/main/assets/schemas")
    // To Gradle, a file that something else puts into an output folder is no change, so the task runs
    // in every build.
    outputs.upToDateWhen { false }
}

tasks.named("preBuild") {
    dependsOn(copyShippedSchemas)
}

// SchemaKeepRulesTest reads proguard-rules.pro, so a change there has to invalidate the test task —
// otherwise Gradle calls it up to date and the check silently stops running.
// The same goes for the schemas that other tests read. They are named at their source, since the assets
// are the output of another task.
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("${project.rootDir}/remote-schemas").withPathSensitivity(PathSensitivity.RELATIVE)
}

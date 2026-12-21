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
        versionCode = 54
        versionName = "0.54"
        ndk { abiFilters += "arm64-v8a" }
    }

    // CI-only release signing: RELEASE_KEYSTORE_PATH is only set in the release-*.yml workflows
    // (decoded from a GitHub Actions secret there), so local `./gradlew assembleRelease` without it
    // still produces an unsigned APK exactly as before.
    val releaseKeystorePath = System.getenv("RELEASE_KEYSTORE_PATH")
    signingConfigs {
        if (releaseKeystorePath != null) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                // Shared across every vox-* app so their signature-level custom permissions
                // (com.voxapps.vox.permission.*) and first-party IPC routing check
                // (PackageManager.checkSignatures()) actually match in release builds — each app
                // previously used its own distinct per-app alias, which are unrelated keys even
                // within the same keystore file, breaking both mechanisms silently until release
                // APKs were installed side-by-side for the first time.
                keyAlias = "vox-apps"
                keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                // Stated rather than defaulted. AGP's default here is v2 alone — while every
                // published release so far is v3. An installed app updates only from an APK signed
                // by the same certificate, so the scheme is not a detail to let a default change.
                // v1 is JAR signing, unnecessary above API 24; minSdk is 29.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // material-icons-extended alone is an ~87MB unshrunk jar (thousands of icon classes);
            // without R8, every unused one ships in the APK. Shrinking is what actually keeps release
            // builds under IzzyOnDroid's size guideline — per-ABI splitting wouldn't help here since
            // the bulk is DEX bytecode, not native libs.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    // Preferences (read mode + session timeout)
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

    // Scheduled jobs (category auto-merge, expense dedup, spending-limit checks)
    implementation(libs.androidx.work.runtime.ktx)

    // Exchange-rate lookups at reporting time (Stage 5)
    implementation(libs.okhttp)

    // Home-screen widget (Jetpack Glance — current best practice over raw RemoteViews/AppWidgetProvider).
    // GlanceTheme itself lives in the base :glance artifact (a transitive dep of glance-appwidget),
    // already gets Material You dynamic color for free — no separate glance-material3 dependency needed.
    implementation(libs.androidx.glance.appwidget)

    // --- Unit tests (JVM, mirror vox-notes) ---
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("app.cash.turbine:turbine:1.2.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("org.json:json:20260719")
}

// The same folder of shipped schemas the other apps copy. Whole folder rather than the one file
// this app reads today: which schemas an app understands is decided by the code that loads them,
// not by a list in a build script.
val copyShippedSchemas = tasks.register<Copy>("copyShippedSchemas") {
    group = "build"
    description = "Copies this app's schemas (and any shared ones) into src/main/assets/schemas/"
    from("${project.rootDir}/remote-schemas/expenses") { include("*.json") }
    from("${project.rootDir}/remote-schemas/shared") { include("*.json") }
    // The signed manifest travels with the app so a *fresh* install has a rollback floor. Without
    // it lastSerial starts at zero and a first launch would accept any old, validly-signed manifest
    // — rollback protection would only ever protect installs that had already seen something newer.
    from("${project.rootDir}/remote-schemas") { include("manifest.json") }
    into("${projectDir}/src/main/assets/schemas")
}

tasks.named("preBuild") {
    dependsOn(copyShippedSchemas)
}

// SchemaKeepRulesTest reads proguard-rules.pro, so a change there has to invalidate the test task —
// otherwise Gradle calls it up to date and the check silently stops running (which it did).
tasks.withType<Test>().configureEach {
    inputs.file("proguard-rules.pro").withPathSensitivity(PathSensitivity.RELATIVE)
}

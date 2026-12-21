plugins {
    `kotlin-dsl`
}

dependencies {
    // The Android Gradle plugin is on the consuming build's classpath already; the conventions
    // compile against its API at the catalogue's version and take the classes from there at runtime.
    compileOnly(libs.android.gradle.api)
}

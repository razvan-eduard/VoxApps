plugins {
    `kotlin-dsl`
}

dependencies {
    // The Android and the CycloneDX Gradle plugins are on the consuming build's classpath already; the
    // conventions compile against their API at the catalogue's version and take the classes from there
    // at runtime.
    compileOnly(libs.android.gradle.api)
    // By the plugin entry and its marker artifact. With a library entry on the same version, Dependabot
    // would raise neither: it looks for a library where the root build gets its dependencies, which is
    // not the plugin portal.
    compileOnly(libs.plugins.cyclonedx.map { "${it.pluginId}:${it.pluginId}.gradle.plugin:${it.version}" })
}

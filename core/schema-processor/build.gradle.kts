plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(11)
}

dependencies {
    implementation(project(":core:schema-annotations"))
    implementation(libs.ksp.symbol.processing.api)
}

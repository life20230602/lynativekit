// Compile check for the Android libraries under packages/*/android. Not published: hosts include the libraries
// from node_modules/@lynativekit/<name>/android (see the root README). This project only supplies what a host build
// would: the Android Gradle plugin, Kotlin and the repositories.
plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.kapt) apply false
}

subprojects {
    // Keep Kotlin stdlib on the plugins' version and the Lynx artifacts on 4.2.0 / PrimJS 4.2.1, like the hosts do.
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin") useVersion(libs.versions.kotlin.get())
            if (requested.group == "org.lynxsdk.lynx") {
                if (requested.name == "primjs") useVersion(libs.versions.primjs.get()) else useVersion(libs.versions.lynxSdk.get())
            }
        }
    }
}

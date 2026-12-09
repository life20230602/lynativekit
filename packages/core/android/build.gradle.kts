// Android library of @lynativekit/core. A host includes it straight from node_modules (settings.gradle.kts):
//   include(":lynativekit-core")
//   project(":lynativekit-core").projectDir = file("../node_modules/@lynativekit/core/android")
// The host build provides the Android Gradle plugin and Kotlin (no versions here).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Optional overrides in the host's gradle.properties: lynativekit.lynxVersion, lynativekit.compileSdk, lynativekit.coreProject.
val lynxVersion = (findProperty("lynativekit.lynxVersion") as String?) ?: "4.2.0"

android {
    namespace = "io.lynativekit.core"
    compileSdk = ((findProperty("lynativekit.compileSdk") as String?) ?: "34").toInt()
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Every Kotlin task, kapt stubs included, targets the same JVM as javac.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "11"
}

dependencies {
    api("androidx.core:core-ktx:1.10.1")
    api("androidx.activity:activity-ktx:1.8.0")
    // The host app brings the Lynx engine; plugins only compile against it.
    compileOnly("org.lynxsdk.lynx:lynx:$lynxVersion")
    compileOnly("org.lynxsdk.lynx:lynx-jssdk:$lynxVersion")
}

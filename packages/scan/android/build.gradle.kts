// Android library of @lynativekit/scan. A host includes it straight from node_modules (settings.gradle.kts):
//   include(":lynativekit-scan")
//   project(":lynativekit-scan").projectDir = file("../node_modules/@lynativekit/scan/android")
// The host build provides the Android Gradle plugin and Kotlin (no versions here).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

// Optional overrides in the host's gradle.properties: lynativekit.lynxVersion, lynativekit.compileSdk, lynativekit.coreProject.
val lynxVersion = (findProperty("lynativekit.lynxVersion") as String?) ?: "4.2.0"
val coreProject = (findProperty("lynativekit.coreProject") as String?) ?: ":lynativekit-core"

android {
    namespace = "io.lynativekit.scan"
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
    api(project(coreProject))
    // Generates the invokers for @LynxProp / @LynxUIMethod on this module's UI classes.
    kapt("org.lynxsdk.lynx:lynx-processor:$lynxVersion")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.zxing:core:3.5.3")
    // The host app brings the Lynx engine; plugins only compile against it.
    compileOnly("org.lynxsdk.lynx:lynx:$lynxVersion")
    compileOnly("org.lynxsdk.lynx:lynx-jssdk:$lynxVersion")
}

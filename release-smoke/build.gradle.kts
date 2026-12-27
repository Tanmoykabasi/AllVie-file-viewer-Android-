plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.allvie.app.release.test"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.allvie.app.release.test"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "4.2-test"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Standalone packaging intentionally includes runner dependencies that an androidTest
// variant would omit because the unoptimized target app normally supplies them.
dependencies {
    implementation(libs.junit)
    implementation(libs.androidx.junit)
    implementation("androidx.test:runner:1.6.1")
}

plugins {
    id("com.android.application") version "9.2.1"
}

android {
    namespace = "ai.solarity.statusline"
    compileSdk = 36
    defaultConfig {
        applicationId = "ai.solarity.statusline"
        minSdk = 31
        targetSdk = 36
        versionCode = 6
        versionName = "1.2.2"
        // The nightly release passes its version as Gradle properties (owner order 2026-12-20).
        (findProperty("statuslineVersionCode") as String?)?.let { versionCode = it.toInt() }
        (findProperty("statuslineVersionName") as String?)?.let { versionName = it }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures {
        aidl = true
        buildConfig = true
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { abortOnError = true }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

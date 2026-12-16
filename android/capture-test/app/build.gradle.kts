plugins {
    id("com.android.application")
}

android {
    namespace = "com.notificationmirror.capturetest"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.notificationmirror.capturetest"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-capture"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

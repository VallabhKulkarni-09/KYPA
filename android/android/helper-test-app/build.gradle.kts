// Test-only helper app: posts synthetic notifications for the instrumented listener test
// (task 13.7) and for the S24 latency measurement (task 18.1). Never shipped.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.notificationmirror.helpertest"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.notificationmirror.helpertest"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-helper"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        // Test-only app with no UI strings, icon or user data.
        disable += setOf("SetTextI18n", "MissingApplicationIcon", "DataExtractionRules")
    }
}

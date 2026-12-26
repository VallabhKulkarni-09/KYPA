pluginManagement {
    val flutterSdkPath =
        run {
            val properties = java.util.Properties()
            file("local.properties").inputStream().use { properties.load(it) }
            val flutterSdkPath = properties.getProperty("flutter.sdk")
            require(flutterSdkPath != null) { "flutter.sdk not set in local.properties" }
            flutterSdkPath
        }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// Versions aligned with android/capture-test (AGP 9.5.3, Gradle 9.9.4) and
// shared/kotlin (Kotlin 2.5.0). See android/README.md for the compatibility notes.
plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}

include(":app")
// Test-only app that posts synthetic notifications (instrumented test, S24 latency run).
include(":helper-test-app")

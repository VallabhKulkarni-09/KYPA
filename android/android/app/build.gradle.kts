plugins {
    id("com.android.application")
    id("kotlin-android")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Relay host fixed at build time (Requirement 18.6). Override with
// `-Pnm.relayHost=relay.example.org` or in ~/.gradle/gradle.properties. Host name only:
// the app derives https:// and wss:// URLs from it and has no runtime override.
val relayHost: String = (findProperty("nm.relayHost") as String?) ?: "relay.notificationmirror.invalid"
require(Regex("^[A-Za-z0-9.-]+(:[0-9]{1,5})?$").matches(relayHost)) {
    "nm.relayHost must be a bare host name (optionally :port) without a scheme or path"
}

// Repository root (android/android/.. /..), used for shared sources and test fixtures.
val repoRoot: File = rootProject.projectDir.parentFile.parentFile

val androidTestVectorsDir: File = layout.buildDirectory.dir("generated/nmVectorAssets").get().asFile
val copyCryptoVectors =
    tasks.register<Copy>("copyCryptoVectorsForAndroidTest") {
        from(File(repoRoot, "shared/crypto-vectors.json"))
        into(androidTestVectorsDir)
    }
tasks.matching { it.name.contains("AndroidTest") && it.name != "copyCryptoVectorsForAndroidTest" }
    .configureEach { dependsOn(copyCryptoVectors) }

android {
    namespace = "com.notificationmirror.app"
    compileSdk = 37
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "com.notificationmirror.app"
        minSdk = 26
        targetSdk = 37
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "RELAY_HTTPS_URL", "\"https://$relayHost\"")
        buildConfigField("String", "RELAY_WSS_URL", "\"wss://$relayHost/ws\"")
    }

    buildFeatures {
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // One CryptoEngine implementation: compile it from shared/kotlin (Req 9.11).
            java.srcDir(File(repoRoot, "shared/kotlin/src/main/kotlin"))
        }
        getByName("androidTest") {
            // shared/crypto-vectors.json, copied in by copyCryptoVectorsForAndroidTest.
            assets.srcDir(androidTestVectorsDir)
        }
    }

    buildTypes {
        release {
            // Signing with the debug keys for now, so `flutter run --release` works.
            // A release signing config is out of scope for the MVP (APK distribution).
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
    testImplementation("io.kotest:kotest-property:6.3.0")
    testImplementation("org.json:json:20261213")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

// `./gradlew integrationTest` runs only the tests tagged "integration" (JVM host against the
// real relay on loopback). `testDebugUnitTest` on its own excludes them.
val integrationRun = gradle.startParameter.taskNames.any { it.substringAfterLast(':') == "integrationTest" }

tasks.withType<Test>().configureEach {
    useJUnitPlatform {
        if (integrationRun) includeTags("integration") else excludeTags("integration")
    }
    systemProperty("nm.repoRoot", repoRoot.absolutePath)
    systemProperty("vectors.path", File(repoRoot, "shared/crypto-vectors.json").absolutePath)
    if (integrationRun) outputs.upToDateWhen { false }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

tasks.register("integrationTest") {
    group = "verification"
    description = "Runs the JVM SessionController test against the real relay in server/."
    dependsOn("testDebugUnitTest")
}

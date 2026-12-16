plugins {
    kotlin("jvm") version "2.5.0"
}

group = "nm"
version = "0.0.0"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("vectors.path", rootProject.file("../crypto-vectors.json").absolutePath)
    testLogging {
        events("passed", "skipped", "failed")
    }
}

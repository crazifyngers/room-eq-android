import org.gradle.api.tasks.testing.logging.TestExceptionFormat

// Pure Kotlin/JVM library: all signal processing lives here (no Android dependencies),
// so it can be unit-tested on a plain JVM host without a phone or emulator.
plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

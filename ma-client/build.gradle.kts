import org.gradle.api.tasks.testing.logging.TestExceptionFormat

// Pure Kotlin/JVM Music Assistant WebSocket client + DSP editor. No Android dependencies, so it is
// unit-tested on the host against a fake (TLS) WebSocket server.
plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // FakeMaServer lives in testFixtures so :engine can dry-run the whole session against it.
    testFixturesImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testFixturesImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")

    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

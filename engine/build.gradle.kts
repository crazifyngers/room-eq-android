import org.gradle.api.tasks.testing.logging.TestExceptionFormat

// Pure Kotlin/JVM measurement session: capture orchestration, analysis, fit and Music Assistant write-back.
// No Android dependencies, so the whole measure -> fit -> apply flow is dry-run on the host against the fake MA server.
plugins {
    kotlin("jvm")
    application
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core"))
    api(project(":ma-client"))

    // LevelMatchFixture and LevelRoom (a fake Music Assistant with a simulated room) live in testFixtures so the app's tests can run them too
    testFixturesApi(testFixtures(project(":ma-client")))
    testImplementation(testFixtures(project(":ma-client")))
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Conscrypt is the TLS stack on Android; the desktop JVM uses SunJSSE, which accepts socket calls Conscrypt rejects.
    // The Conscrypt serving tests run the test-sound server on it.
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.10.0")
}

// ./gradlew :engine:run --args="<out dir>" writes the hosted stimulus WAVs + manifest (see StimulusFiles).
application {
    mainClass.set("app.roomeq.android.engine.StimuliKt")
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    // Two test JVMs: the tests bind port 0 (random) and use per-test temp dirs, so classes do not share state.
    maxParallelForks = 2
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

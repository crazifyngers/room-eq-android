plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.roomeq.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.roomeq.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 36
        versionName = "0.3.7rc5"
    }

    // Release signing: set ROOMEQ_KEYSTORE (path), ROOMEQ_KEYSTORE_PASS_FILE (a file holding the password) and optionally
    // ROOMEQ_KEY_ALIAS (default "roomeq") in the environment. Building a release package without them fails (see the
    // check at the end of this file); compiling, linting and unit tests do not need the keystore.
    val releaseKeystore = System.getenv("ROOMEQ_KEYSTORE")
    val releasePassFile = System.getenv("ROOMEQ_KEYSTORE_PASS_FILE")
    if (releaseKeystore != null && releasePassFile != null && file(releaseKeystore).isFile && file(releasePassFile).isFile) {
        signingConfigs.create("release") {
            val pass = file(releasePassFile).readText().trim()
            storeFile = file(releaseKeystore)
            storePassword = pass
            keyAlias = System.getenv("ROOMEQ_KEY_ALIAS") ?: "roomeq"
            keyPassword = pass
        }
    }

    buildTypes {
        // The published APK: not debuggable (ART optimises it fully). No minify: nothing here needs shrinking.
        getByName("release") {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isDebuggable = false
            isMinifyEnabled = false
        }
    }

    packaging {
        resources { excludes += setOf("META-INF/versions/9/previous-compilation-data.bin", "META-INF/*.kotlin_module") }
    }

    testOptions {
        // the screenshot test (Robolectric) needs the app's resources (themes, values-night)
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    implementation(project(":engine"))
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Host-side screenshots of every screen (Robolectric native graphics; JUnit 4 runs on the platform through the vintage engine).
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
    testImplementation("org.robolectric:robolectric:4.18.1")
    // the level-match summary screenshots come from a real run of the flow against the fake Music Assistant and simulated room
    testImplementation(testFixtures(project(":engine")))
}

// A release package must never be signed with a fallback key: stop before any signing happens when the keystore is missing.
val releaseSigningProblem: String? = run {
    val ks = System.getenv("ROOMEQ_KEYSTORE")
    val pf = System.getenv("ROOMEQ_KEYSTORE_PASS_FILE")
    when {
        ks.isNullOrBlank() || pf.isNullOrBlank() -> "ROOMEQ_KEYSTORE and ROOMEQ_KEYSTORE_PASS_FILE must both be set"
        !file(ks).isFile -> "the keystore file named by ROOMEQ_KEYSTORE does not exist"
        !file(pf).isFile -> "the password file named by ROOMEQ_KEYSTORE_PASS_FILE does not exist"
        else -> null
    }
}
if (releaseSigningProblem != null) {
    val problem = releaseSigningProblem
    tasks.matching { it.name in setOf("packageRelease", "bundleRelease", "signReleaseBundle", "assembleRelease") }.configureEach {
        doFirst { throw GradleException("Release build needs the release signing key: $problem. Refusing to sign with the debug key.") }
    }
}

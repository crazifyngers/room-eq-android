// Plugin versions are declared once, here, and match the verified Android toolchain template
// (Gradle 8.14.8, AGP 8.13.2, Kotlin 2.2.21, JDK 17). Modules apply the plugins without a version.
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
}

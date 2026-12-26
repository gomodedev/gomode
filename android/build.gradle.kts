// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.versions)
}

// Android validation uses --quiet. Keep failing test names and full exceptions visible.
subprojects {
    tasks.withType<Test>().configureEach {
        // runTest bounds a test body by wall time, 60 s by default. Robolectric bodies block in real-time Compose and
        // Looper waits that carry their own deadlines, and a loaded host starves a progressing body past 60 s.
        // GoModeTestRunner sets the same budget on devices.
        systemProperty("kotlinx.coroutines.test.default_timeout", "3m")
        testLogging {
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            quiet {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}

// Reject unstable candidates (alpha, beta, rc) when checking for updates.
fun isStable(version: String): Boolean {
    val upper = version.uppercase()
    val stableKeyword = listOf("RELEASE", "FINAL", "GA").any { upper.contains(it) }
    val regex = "^[0-9,.v-]+(-r)?$".toRegex()
    return stableKeyword || regex.matches(version)
}

tasks.withType<com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask> {
    rejectVersionIf {
        !isStable(candidate.version) && isStable(currentVersion)
    }
}

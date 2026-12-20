import io.gitlab.arturbosch.detekt.Detekt
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.sqldelight) apply false
}

val catalog = libs
val jvmVersion = 21

// JUnit 5 silently skips a test method that returns a value, so a test written as `fun x() = runBlocking { ... }` whose
// last line returns something never runs, and the report looks fine. Require `: Unit` on expression-bodied tests.
val checkTestReturnTypes = tasks.register("checkTestReturnTypes") {
    val sources = fileTree(rootDir) {
        include("**/src/test/**/*.kt")
        exclude("**/build/**")
    }
    doLast {
        val risky = Regex("""@Test\s+fun\s+(`[^`]+`|\w+)\(\)\s*=""")
        val bad = sources.files.flatMap { file ->
            risky.findAll(file.readText()).map { "${file.relativeTo(rootDir)}: ${it.groupValues[1]}" }.toList()
        }
        if (bad.isNotEmpty()) {
            throw GradleException("JUnit 5 skips tests that return a value. Declare these with `: Unit`:\n" + bad.joinToString("\n"))
        }
    }
}

subprojects {
    // Parent folders such as :core and :platforms have no build file and hold no code.
    if (!file("build.gradle.kts").exists()) return@subprojects

    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "io.gitlab.arturbosch.detekt")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    group = "autopost"
    // One version for the app and its installer (the update check compares it). Numbers only: an MSI needs them.
    version = "1.0.0"

    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(jvmVersion)
        compilerOptions {
            allWarningsAsErrors.set(true)
        }
    }

    extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
        buildUponDefaultConfig = true
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
        parallel = true
    }

    tasks.withType<Detekt>().configureEach {
        // Detekt 1.23 runs on JDK 21 bytecode level at most.
        jvmTarget = "21"
        // Generated code (SQLDelight) is not ours to lint.
        exclude { it.file.invariantSeparatorsPath.contains("/build/") }
        reports {
            html.required.set(true)
            sarif.required.set(true)
            xml.required.set(false)
            txt.required.set(false)
        }
    }

    // `detekt` (part of `check`) has no type resolution. `detektMain` adds the type-aware rules,
    // such as the ban on `!!` outside tests, so `build` runs both.
    tasks.named("check") { dependsOn("detektMain", checkTestReturnTypes) }

    extensions.configure<KtlintExtension> {
        version.set(catalog.versions.ktlint.asProvider().get())
        ignoreFailures.set(false)
    }

    // Generated code (SQLDelight) is skipped by the [**/build/**] section in .editorconfig.

    dependencies {
        "testImplementation"(platform(catalog.junit.bom))
        "testImplementation"(catalog.junit.jupiter)
        "testImplementation"(catalog.kotlin.test.junit5)
        "testRuntimeOnly"(catalog.junit.platform.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // Tests never talk to real Telegram and never send.
        environment("AUTOPOST_DRY_RUN", "1")
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

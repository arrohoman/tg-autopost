import org.jetbrains.compose.desktop.application.dsl.TargetFormat

// Compose UI, navigation, tray, single-instance lock, first-run checklist.
plugins {
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(project(":core:secrets"))
    implementation(project(":core:logging"))
    implementation(project(":telegram"))
    implementation(project(":approvalbot"))
    implementation(project(":pipeline"))
    implementation(project(":ai"))
    implementation(project(":scheduler"))
    implementation(project(":groupsearch"))
    implementation(project(":browser"))
    implementation(project(":platforms:facebook"))

    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.swing)

    testImplementation(project(":testing"))
}

// Only `-Pautopost.release=true` makes a release build. Everything else is the dev profile,
// in which dry run is forced on and cannot be switched off (CLAUDE.md guardrail 12).
val isRelease = providers.gradleProperty("autopost.release").map { it.trim() == "true" }.getOrElse(false)
val profileArg = "-Dautopost.profile=${if (isRelease) "release" else "dev"}"

val jdk21Home = javaToolchains
    .launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
    .map { it.metadata.installationPath.asFile.absolutePath }

compose.desktop {
    application {
        mainClass = "autopost.desktop.MainKt"
        javaHome = jdk21Home.get()
        jvmArgs += profileArg

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            // From `suggestRuntimeModules`. java.sql is needed by the database driver.
            modules("java.instrument", "java.sql", "jdk.unsupported")
            // Code name until the product name is decided. It must not contain "Telegram"
            // unless "Unofficial" comes first (Telegram API Terms 2.3 and 2.4).
            packageName = "autopost"
            packageVersion = "1.0.0"
            description = "Social posting CRM for permitted destinations"
            vendor = "autopost"
            windows {
                // Fixed upgrade code: never change it, or upgrades install side by side.
                upgradeUuid = "6f1d2c1e-9b7a-4f43-8a51-3c2f0e7d9a14"
                menuGroup = "autopost"
                perUserInstall = false
                shortcut = true
                menu = true
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    // `./gradlew :app-desktop:run` is always a dev run with dry run forced.
    environment("AUTOPOST_DRY_RUN", "1")
}

val testClasspath: FileCollection = the<SourceSetContainer>()["test"].runtimeClasspath

tasks.named<Test>("test") {
    inputs.files(testClasspath)
    // The single-instance test starts a second JVM with the same classpath.
    doFirst { systemProperty("autopost.test.classpath", testClasspath.asPath) }
}

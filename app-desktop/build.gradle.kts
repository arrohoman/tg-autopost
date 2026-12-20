import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipInputStream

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
    implementation(compose.materialIconsExtended)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.jna.platform)

    testImplementation(project(":testing"))
}

// Only `-Pautopost.release=true` makes a release build. Everything else is the dev profile,
// in which dry run is forced on and cannot be switched off (CLAUDE.md guardrail 12).
val isRelease = providers.gradleProperty("autopost.release").map { it.trim() == "true" }.getOrElse(false)
val profileArg = "-Dautopost.profile=${if (isRelease) "release" else "dev"}"

val jdk21Home = javaToolchains
    .launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
    .map { it.metadata.installationPath.asFile.absolutePath }

// TDLib: the pinned Windows x64 build published by the TDLib workflow (native/tdlib/tdlib.properties).
// Downloaded once, checked against the pinned SHA-256 and bundled as an app resource.
val tdlibPin = Properties().apply { rootProject.file("native/tdlib/tdlib.properties").reader().use { load(it) } }
val tdlibResources = layout.buildDirectory.dir("tdlib-resources")
val fetchTdlib = tasks.register("fetchTdlib") {
    description = "Downloads the pinned tdjson.dll release and checks its SHA-256."
    val sha256 = tdlibPin.getProperty("sha256").orEmpty().trim().lowercase()
    val url = "https://github.com/${tdlibPin.getProperty("repository")}/releases/download/" +
        "${tdlibPin.getProperty("releaseTag")}/${tdlibPin.getProperty("asset")}"
    inputs.property("sha256", sha256)
    inputs.property("url", url)
    outputs.dir(tdlibResources)
    onlyIf("a TDLib release is pinned") { sha256.isNotEmpty() }
    doLast {
        val bytes = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()
            .send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofByteArray())
            .also { check(it.statusCode() == 200) { "Download of $url failed with HTTP ${it.statusCode()}" } }
            .body()
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(actual == sha256) { "TDLib download $url has SHA-256 $actual, expected $sha256. Refusing to bundle it." }
        val target = tdlibResources.get().dir("windows").asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.filter { !it.isDirectory }.forEach { entry ->
                val name = File(entry.name).name
                if (name in setOf("tdjson.dll", "LICENSE_1_0.txt", "BUILD-INFO.txt")) File(target, name).writeBytes(zip.readBytes())
            }
        }
        check(File(target, "tdjson.dll").isFile) { "The TDLib zip has no tdjson.dll" }
    }
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(fetchTdlib) }

compose.desktop {
    application {
        mainClass = "autopost.desktop.MainKt"
        javaHome = jdk21Home.get()
        jvmArgs += profileArg
        jvmArgs += "-Dautopost.version=${project.version}"

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            appResourcesRootDir.set(tdlibResources)
            // From `suggestRuntimeModules`. java.sql is needed by the database driver.
            // jdk.crypto.ec checks the update signature (Ed25519); java.net.http fetches updates.
            modules("java.instrument", "java.sql", "jdk.unsupported", "jdk.crypto.ec", "java.net.http")
            // Code name until the product name is decided. It must not contain "Telegram"
            // unless "Unofficial" comes first (Telegram API Terms 2.3 and 2.4).
            packageName = "autopost"
            packageVersion = project.version.toString()
            description = "Social posting CRM for permitted destinations"
            // Shown by the installer before it installs anything (Sprint 14).
            licenseFile.set(project.file("src/main/resources/docs/EULA.txt"))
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

rootProject.name = "autopost"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

plugins {
    // Provisions the pinned JDK 21 toolchain when it is not installed locally.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
}

// Gradle modules. helper-python, native/tdlib and installer are not Gradle modules.
include(
    ":app-desktop",
    ":core:domain",
    ":core:data",
    ":core:secrets",
    ":core:logging",
    ":telegram",
    ":approvalbot",
    ":pipeline",
    ":ai",
    ":scheduler",
    ":groupsearch",
    ":browser",
    ":platforms:facebook",
    ":testing",
)

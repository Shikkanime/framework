pluginManagement {
    if (file("tools/kotlin-linter/settings.gradle.kts").isFile)
        includeBuild("tools/kotlin-linter")

    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "shikkanime-framework"

include(
    ":core",
    ":exposed",
    ":validator",
    ":ktor",
    ":ktor-test",
    ":cache",
    ":monitoring",
    ":koin",
    ":koin-exposed",
    ":plugin"
)
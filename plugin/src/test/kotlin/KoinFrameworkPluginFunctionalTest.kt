package fr.shikkanime.framework.plugin

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class KoinFrameworkPluginFunctionalTest {

    @Nested
    @DisplayName("tests for KoinFrameworkPlugin functional compilation and runtime execution")
    inner class CompilationAndRuntimeTests {

        @TempDir
        lateinit var projectDir: File

        @Test
        @DisplayName("should compile Koin annotations and resolve Service at runtime using startKoin")
        fun `should compile Koin annotations and resolve Service at runtime using startKoin`() {
            // Given
            val kotlinVersion = requireNotNull(System.getProperty("kotlinVersion")) {
                "System property 'kotlinVersion' must be set"
            }
            val frameworkVersion = requireNotNull(System.getProperty("frameworkVersion")) {
                "System property 'frameworkVersion' must be set"
            }

            File(projectDir, "settings.gradle.kts")
                .writeText(
                """
                pluginManagement {
                    repositories {
                        mavenLocal()
                        mavenCentral()
                        gradlePluginPortal()
                    }
                }

                rootProject.name = "koin-plugin-functional-test"
                """.trimIndent()
            )

            File(projectDir, "gradle.properties")
                .writeText(
                """
                version=1.0.0-consumer
                org.gradle.jvmargs=-Xmx768m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC
                """.trimIndent()
            )

            // Resolve fr.shikkanime.framework.koin from mavenLocal() alongside kotlin("jvm")
            // so both plugins share the same plugins classloader; TestKit's withPluginClasspath()
            // isolates koin-compiler-gradle-plugin's kotlin-gradle-plugin-api in a separate
            // classloader and prevents KotlinCompilerPluginSupportPlugin discovery.
            File(projectDir, "build.gradle.kts")
                .writeText(
                """
                plugins {
                    kotlin("jvm") version "$kotlinVersion"
                    id("fr.shikkanime.framework.koin") version "$frameworkVersion"
                }

                repositories {
                    mavenLocal()
                    mavenCentral()
                    gradlePluginPortal()
                }

                dependencies {
                    testImplementation(kotlin("test"))
                }

                tasks.test {
                    useJUnitPlatform()
                }
                """.trimIndent()
            )

            val mainSourceDir = File(projectDir, "src/main/kotlin/example")
                .apply { mkdirs() }
            File(mainSourceDir, "App.kt")
                .writeText(
                """
                package example

                import org.koin.core.annotation.ComponentScan
                import org.koin.core.annotation.KoinApplication
                import org.koin.core.annotation.Module
                import org.koin.core.annotation.Single

                @Single
                class Repository {
                    fun getMessage(): String = "ok"
                }

                @Single
                class Service(val repository: Repository) {
                    fun message(): String = repository.getMessage()
                }

                @Module
                @ComponentScan
                class AppModule

                @KoinApplication(modules = [AppModule::class])
                object TestApp
                """.trimIndent()
            )

            val testSourceDir = File(projectDir, "src/test/kotlin/example")
                .apply { mkdirs() }
            File(testSourceDir, "KoinPluginIntegrationTest.kt")
                .writeText(
                """
                package example

                import org.koin.core.context.stopKoin
                import org.koin.plugin.module.dsl.startKoin
                import kotlin.test.AfterTest
                import kotlin.test.Test
                import kotlin.test.assertEquals
                import kotlin.test.assertSame

                class KoinPluginIntegrationTest {

                    @AfterTest
                    fun tearDown() {
                        stopKoin()
                    }

                    @Test
                    fun `should resolve Service from KoinApplication`() {
                        val koinApp = startKoin<TestApp>()
                        val service = koinApp.koin.get<Service>()
                        val secondService = koinApp.koin.get<Service>()
                        assertEquals("ok", service.message())
                        assertSame(service, secondService)
                    }
                }
                """.trimIndent()
            )

            // When
            val result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withArguments("test", "--stacktrace")
                .forwardOutput()
                .build()

            // Then
            assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        }
    }
}

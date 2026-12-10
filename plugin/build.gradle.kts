plugins {
    `java-gradle-plugin`
    id("buildsrc.convention.kotlin-jvm")
}

gradlePlugin {
    plugins {
        create("ktorFrameworkPlugin") {
            id = "fr.shikkanime.framework.ktor"
            implementationClass = "fr.shikkanime.framework.plugin.KtorFrameworkPlugin"
        }
        create("koinFrameworkPlugin") {
            id = "fr.shikkanime.framework.koin"
            implementationClass = "fr.shikkanime.framework.plugin.KoinFrameworkPlugin"
        }
    }
}

dependencies {
    implementation(libs.ktorGradlePlugin)
    implementation(libs.koinGradlePlugin)

    testImplementation(gradleTestKit())
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinGradlePlugin)
    testImplementation(libs.bundles.testEcosystem)
}

tasks.named<Test>("test") {
    dependsOn(":koin:publishToMavenLocal", ":plugin:publishToMavenLocal")
    systemProperty("kotlinVersion", libs.versions.kotlin.get())
    systemProperty("frameworkVersion", project.version.toString())
}

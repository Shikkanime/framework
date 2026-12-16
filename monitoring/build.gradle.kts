plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(project(":core"))
    api(project(":ktor"))
    testImplementation(kotlin("test"))
    testImplementation(libs.bundles.testEcosystem)
    testImplementation(libs.ktorClientMock)
    testImplementation(project(":ktor-test"))
    testImplementation(project(":exposed"))
    testImplementation(project(":cache"))
    testImplementation(libs.h2)
}

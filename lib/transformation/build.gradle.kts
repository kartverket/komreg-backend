plugins {
    id("komreg.kotlin-common")
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":lib:core-api"))
    api(project(":lib:regulering-dto"))

    api(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(kotlin("reflect"))

    // Testing
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.mockk)
    testImplementation(libs.assertk)
    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.extensions.arrow)
}

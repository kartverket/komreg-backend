import dev.monosoul.jooq.GenerateJooqClassesTask

plugins {
    id("komreg.kotlin-common")
    alias(libs.plugins.jooq.docker)
    application
    alias(libs.plugins.ktor.plugin)
    alias(libs.plugins.kotlin.serialization)
    id("komreg.docker-context")
}

dockerContext.tokens["DEFAULT_HTTP_PORT"] = project.findProperty("regulering.api.server.defaultHttpPort") ?: 8082

ktor {
    openApi {
        enabled = true
        codeInferenceEnabled = true
        onlyCommented = false
    }
}

application {
    mainClass = "no.kartverket.komreg.regulering.api.server.ReguleringApiServerKt"
}

repositories {
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation(project(":lib:regulering-dto"))
    implementation(project(":lib:regulering-mapping"))
    implementation(project(":lib:transformation"))

    // Matrikkel API client
    implementation(project(":lib:matrikkelapi-client"))
    implementation(libs.apache.cxf.rt.frontend.jaxws)
    implementation(libs.apache.cxf.rt.transports.http)

    // Bygg GeoJSON fra Matrikkel API
    implementation(libs.spatialk.geojson.jvm)

    implementation(libs.jts.core)

    // Brukt for for å plassere config filer (secret file)
    implementation(libs.directories)

    implementation(libs.kotlinx.coroutines.core)

    // Ktor dependencies
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.opentelemetry.ktor)
    implementation(libs.ktor.server.khealth)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.openapi)
    implementation(libs.ktor.server.swagger)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.client.cio)

    // jOOQ dependencies
    implementation(libs.jooq)
    implementation(libs.jooq.kotlin.coroutines)
    jooqCodegen(libs.postgresql)

    // Database dependencies
    implementation(libs.r2dbc.postgresql)
    implementation(libs.r2dbc.pool)
    runtimeOnly(libs.postgresql)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgres)

    // Telemetry dependencies
    implementation(platform(libs.opentelemetry.bom.alpha))
    runtimeOnly(libs.opentelemetry.sdk.core)
    implementation(libs.opentelemetry.sdk.extension.autoconfigure)
    implementation(libs.opentelemetry.runtime.telemetry)
    runtimeOnly(libs.opentelemetry.logback.mdc)
    implementation(libs.opentelemetry.semconv)
    runtimeOnly(libs.opentelemetry.exporter.otlp)

    // Logging dependencies
    implementation(libs.logback.classic)
    runtimeOnly(libs.logstash.logback.encoder)
    implementation(libs.slf4j.jul.to.slf4j)

    testImplementation(libs.assertk)
    testImplementation(libs.kotest.runner)
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.assertk)
    testImplementation(testFixtures(project(":lib:transformation")))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.testcontainers.postgresql)
}

tasks.named<ProcessResources>("processResources") {
    inputs.property("dockerContextTokens", dockerContext.tokens)

    doFirst {
        filesMatching("**/application.conf") {
            filter<org.apache.tools.ant.filters.ReplaceTokens>(
                "tokens" to dockerContext.tokens.mapValues {
                    when (val value = it.value) {
                        is Provider<*> -> value.get()
                        else -> value
                    }.toString()
                }
            )
        }
    }
}

// Disse er treige, vi trenger kunn installDist
tasks.named("distZip").configure { enabled = false }
tasks.named("distTar").configure { enabled = false }
tasks.named("shadowJar").configure { enabled = false }
tasks.named("startShadowScripts").configure { enabled = false }
tasks.named("shadowDistTar").configure { enabled = false }
tasks.named("shadowDistZip").configure { enabled = false }


tasks.named<GenerateJooqClassesTask>("generateJooqClasses") {
    basePackageName = "no.kartverket.komreg.regulering.api.server.persistence.jooq"
    schemas = hashSetOf("public")
    outputSchemaToDefault.add("public")
    usingJavaConfig {
        name = "org.jooq.codegen.KotlinGenerator"
        generate.apply {
            withPojos(false)
            withPojosAsKotlinDataClasses(true)
            withImmutablePojos(true)
            withKotlinNotNullRecordAttributes(true)
        }
    }
}

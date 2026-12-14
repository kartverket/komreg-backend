package no.kartverket.komreg

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.cdimascio.dotenv.dotenv
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.EngineMain
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.path
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.kartverket.komreg.integration.DatabaseDiagnostics
import no.kartverket.komreg.integration.OracleLogin
import no.kartverket.komreg.integration.SchemaManager
import no.kartverket.komreg.regulering.reform.domain.type.NumberingScheme
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.v1
import no.kartverket.komreg.repositories.KjoringRepo
import no.kartverket.komreg.repositories.ReguleringRepo
import no.kartverket.komreg.repositories.TilbakeføringsstatusRepo
import no.kartverket.komreg.repositories.TransformationRepo
import no.kartverket.komreg.routes.*
import no.kartverket.komreg.services.KjoringService
import no.kartverket.komreg.services.ReguleringService
import org.flywaydb.core.Flyway
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

val env = dotenv {
    ignoreIfMissing = true
    systemProperties = true
}

val logger: Logger = LoggerFactory.getLogger(object {}::class.java)

var mottakerUsername: String? = null
var mottakerPassword: String? = null

fun main(args: Array<String>) = EngineMain.main(args)

@Suppress("unused") // Referenced in application.conf
fun Application.module() {
    val metricsRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    val komregJdbcUrl = env["DB_KOMREG_JDBC_URL"]
    val komregDbUsername = env["DB_KOMREG_USERNAME"]
    val komregDbPassword = env["DB_KOMREG_PASSWORD"]

    val komregDbPool = run {
        val hikariConfig = HikariConfig()
        hikariConfig.poolName = "komreg-db-connection"
        hikariConfig.jdbcUrl = komregJdbcUrl
        hikariConfig.username = komregDbUsername
        hikariConfig.password = komregDbPassword
        hikariConfig.minimumIdle = 1
        hikariConfig.keepaliveTime = 600000
        hikariConfig.schema = "komreg"
        HikariDataSource(hikariConfig)
    }

    if (!komregJdbcUrl.isNullOrEmpty()) {
        val flyway = Flyway.configure()
            .schemas("komreg")
            .dataSource(
                komregJdbcUrl,
                komregDbUsername,
                komregDbPassword,
            )
            .load()

        flyway.migrate()
    }

    val jsonSerializer = jsonSerializer()
    val kjoringRepo = KjoringRepo(komregDbPool)
    val reguleringsRepo = ReguleringRepo(komregDbPool, jsonSerializer)
    val tilbakeføringsstatusRepo = TilbakeføringsstatusRepo(komregDbPool)
    val transformationRepo = TransformationRepo(komregDbPool, jsonSerializer)
    val reguleringService = ReguleringService(reguleringsRepo, kjoringRepo)
    val kjoringService = KjoringService(kjoringRepo)
    val schemaManager = SchemaManager(kjoringRepo)

    mottakerUsername = schemaManager.getMottakerUsername()
    mottakerPassword = schemaManager.getMottakerPassword()

    val matrikkelDbUsername = env[mottakerUsername]


    install(MicrometerMetrics) {
        registry = metricsRegistry
    }
    install(CallLogging) {
        level = Level.INFO
        // flitrerer bort kall mot helseendepunkter
        filter { call -> !call.request.path().startsWith("/actuator") }
    }

    logger.info("Current environment: ${System.getenv("environment")}")
    logger.info("Mottaker DB: $matrikkelDbUsername")

    environment.monitor.subscribe(ApplicationStopping) {
        kjoringService.handleShutdown()
    }

    install(ContentNegotiation) {
        json(jsonSerializer)
    }

    val diagnostics = DatabaseDiagnostics(
        komregDataSource = komregDbPool,
        matrikkelJdbcUrl = env["DB_MATRIKKEL_JDBC_URL"],
        oracleLogins = {
            listOf(
                OracleLogin("mottaker", env[mottakerUsername], env[mottakerPassword]),
                OracleLogin("backing", env["DB_MATRIKKEL_BACKING_USERNAME"], env["DB_MATRIKKEL_BACKING_PASSWORD"]),
                OracleLogin("system", env["DB_MATRIKKEL_SYSTEM_USERNAME"], env["DB_MATRIKKEL_SYSTEM_PASSWORD"]),
            )
        },
        mottakerIDb = { kjoringRepo.hentMottakerSkjema().mottaker.toString() },
        mottakerIBruk = { mottakerUsername?.removeSuffix("_USERNAME") },
    )

    launch(Dispatchers.IO) {
        val report = diagnostics.run()
        if (report.ok) {
            logger.info(report.toLogString())
        } else {
            logger.warn(report.toLogString())
        }
    }

    internalRoutes(metricsRegistry, diagnostics)
    reguleringRoutes(reguleringService, reguleringsRepo)

    val numberingScheme = NumberingScheme.fromName(env["APP_NUMBERING_SCHEME"])
    val segmentRegistry = runBlocking {
        SegmentRegistry.v1(numberingScheme)
    }
    kjoringroutes(
        transformationRepo, kjoringRepo, tilbakeføringsstatusRepo,
        reguleringService, reguleringsRepo, komregDbPool, segmentRegistry
    )

    stedsnavnRoutes(reguleringsRepo, kjoringRepo, transformationRepo, segmentRegistry)

    enableFagLogging(komregDbPool)
}

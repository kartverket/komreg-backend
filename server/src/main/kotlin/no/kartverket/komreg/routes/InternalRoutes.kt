package no.kartverket.komreg.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import no.kartverket.komreg.integration.DatabaseDiagnostics

fun Application.internalRoutes(metricsRegistry: PrometheusMeterRegistry, diagnostics: DatabaseDiagnostics) {
    routing {
        // Egen rute utenfor /actuator/health slik at en treg Oracle ikke fører til restart av poden.
        route("/internal/database-status") {
            get {
                val report = diagnostics.run()
                call.respond(if (report.ok) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable, report)
            }
        }

        route("/actuator/health") {
            get {
                call.respond("OK")
            }
        }

        route("/actuator/metrics") {
            get {
                call.respond(metricsRegistry.scrape())
            }
        }
    }
}

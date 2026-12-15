package no.kartverket.komreg.regulering.api.server.route.regulering

import arrow.core.Either
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.route
import io.ktor.utils.io.ExperimentalKtorApi
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.kartverket.komreg.regulering.api.server.persistence.ReformSpecRepository
import no.kartverket.komreg.regulering.api.server.service.kjoring.BackendKlient
import no.kartverket.komreg.regulering.api.server.service.reform.ReformFeil
import no.kartverket.komreg.regulering.api.server.service.reform.ReformSpecService
import no.kartverket.komreg.regulering.api.server.service.reform.ValideringResultat
import no.kartverket.komreg.regulering.api.server.service.reform.parseReformSpec
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("no.kartverket.komreg.regulering.api.server.route.regulering.ReguleringRoute")

@Serializable
data class OpprettetRegulering(val id: Int)

internal const val RELAX_VALIDATION = "relaxValidation"

/**
 * Endepunktene for specer under `/api/reguleringer`. Se `docs/reform-format.md`. OpenAPI-beskrivelsene ligger i
 * [ReguleringOpenApi]. `// ignore!` slår av Ktors kodeinferens, som ellers legger til responser som ikke stemmer
 * (for eksempel `200` på `DELETE` og JSON i stedet for tekst på `400`).
 */
@OptIn(ExperimentalKtorApi::class)
fun Route.reguleringer(
    appJson: Json,
    repository: ReformSpecRepository,
    service: ReformSpecService,
    backend: BackendKlient,
) {
    /** Leser og validerer specen i body. Svarer selv og gir `null` hvis den er ugyldig. */
    suspend fun RoutingCall.validSpec(relaxValidation: Boolean): ReformSpec? {
        val spec = when (val parsed = appJson.parseReformSpec(receiveText())) {
            is Either.Left -> {
                respond(HttpStatusCode.UnprocessableEntity, ValideringResultat.ugyldig(listOf(parsed.value)))
                return null
            }

            is Either.Right -> parsed.value
        }
        val feil: List<ReformFeil> = if (relaxValidation) {
            service.validateNonDto(spec)
        } else {
            service.validate(spec)
        }
        if (feil.isNotEmpty()) {
            respond(HttpStatusCode.UnprocessableEntity, ValideringResultat.ugyldig(feil))
            return null
        }
        return spec
    }

    suspend fun RoutingCall.id(): Int? =
        parameters["id"]?.toIntOrNull().also { if (it == null) respond(HttpStatusCode.BadRequest, "Ugyldig id") }

    route("/api/reguleringer") {
        // ignore!
        post("/validering") {
            val spec = when (val parsed = appJson.parseReformSpec(call.receiveText())) {
                is Either.Left -> return@post call.respond(ValideringResultat.ugyldig(listOf(parsed.value)))
                is Either.Right -> parsed.value
            }
            val feil = service.validate(spec)
            call.respond(if (feil.isEmpty()) ValideringResultat.Gyldig else ValideringResultat.ugyldig(feil))
        }.describe(ReguleringOpenApi.valider)

        // ignore!
        post {
            val spec = call.validSpec(call.queryParameters[RELAX_VALIDATION]?.toBoolean() ?: false) ?: return@post
            call.respond(HttpStatusCode.Created, OpprettetRegulering(repository.insert(spec)))
        }.describe(ReguleringOpenApi.opprett)

        // ignore!
        get {
            call.respond(repository.list())
        }.describe(ReguleringOpenApi.list)

        route("/{id}") {
            // ignore!
            get {
                val id = call.id() ?: return@get
                val spec = repository.find(id) ?: return@get call.respond(HttpStatusCode.NotFound)
                val name = spec.navn.replace(Regex("\\s"), "_");
                call.response.headers.append("Content-disposition", value = "attachment; filename=$name.json")
                call.respond(spec)
            }.describe(ReguleringOpenApi.hent)

            // ignore!
            put {
                val id = call.id() ?: return@put
                val spec = call.validSpec(call.queryParameters[RELAX_VALIDATION]?.toBoolean() ?: false) ?: return@put
                if (repository.update(id, spec)) {
                    call.respond(HttpStatusCode.NoContent)
                } else {
                    call.respond(HttpStatusCode.NotFound)
                }
            }.describe(ReguleringOpenApi.oppdater)

            // ignore!
            delete {
                val id = call.id() ?: return@delete
                call.respond(if (repository.delete(id)) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
            }.describe(ReguleringOpenApi.slett)

            // ignore!
            get("/regulering") {
                val id = call.id() ?: return@get
                val spec = repository.find(id) ?: return@get call.respond(HttpStatusCode.NotFound)
                when (val regulering = service.regulering(id, spec)) {
                    is Either.Right -> call.respond(regulering.value)
                    is Either.Left -> call.respond(
                        HttpStatusCode.UnprocessableEntity,
                        ValideringResultat.ugyldig(regulering.value),
                    )
                }
            }.describe(ReguleringOpenApi.regulering)

            // ignore!
            post("/run") {
                val id = call.id() ?: return@post
                val spec = repository.find(id) ?: return@post call.respond(HttpStatusCode.NotFound)
                val response = try {
                    backend.run(spec)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Kunne ikke kalle backend for reform $id", e)
                    return@post call.respondText("Kunne ikke nå backend", status = HttpStatusCode.BadGateway)
                }
                call.respondBytes(response.bodyAsBytes(), response.contentType(), response.status)
            }.describe(ReguleringOpenApi.run)
        }
    }
}

package no.kartverket.komreg.routes

import arrow.core.getOrElse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.kartverket.komreg.KjoringContextImpl
import no.kartverket.komreg.exceptions.MissingPathVariableException
import no.kartverket.komreg.exceptions.ReguleringAlreadyFinishedException
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.compile
import no.kartverket.komreg.repositories.*
import no.kartverket.komreg.services.ReguleringService
import no.kartverket.komreg.services.transformEntities
import no.kartverket.komreg.transformation.IdentTransformer
import no.kartverket.komreg.transformation.LegacyIdentTransformer
import no.kartverket.komreg.transformation.mapInput
import no.kartverket.komreg.transformation.reform.ReformClaimsTransformer
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

fun Application.kjoringroutes(
    transformationRepo: TransformationRepo,
    kjoringRepo: KjoringRepo,
    tilbakeføringsstatusRepo: TilbakeføringsstatusRepo,
    reguleringsService: ReguleringService,
    reguleringRepo: ReguleringRepo,
    komregDataSource: DataSource,
    segmentRegistry: SegmentRegistry,
) {
    val logger: Logger = LoggerFactory.getLogger({}::class.java)
    routing {
        route("/run/{regId}") {
            get {
                try {
                    val regId = call.parameters["regId"] ?: throw MissingPathVariableException("Missing regId")

                    val regulering = reguleringsService.getOrThrowRegulering(regId)
                    val (reguleringName: String, ikrafttredelsesdato, transformer: IdentTransformer) =  when(regulering) {
                        is LegacyRegulering -> {
                            val reguleringsinput = regulering.toReguleringsinput()
                            Triple(
                                reguleringsinput.id,
                                reguleringsinput.ikrafttredelsesdato,
                                LegacyIdentTransformer(mapInput(reguleringsinput))
                            )
}
                        is ReformSpec -> {
                            val claims = regulering.compile(segmentRegistry).getOrElse {errs ->
                                throw IllegalStateException("Ugyldig regulering" + errs.joinToString("\n\t- ", ":\n\t- "))
                            }
                            Triple(regulering.navn, regulering.ikrafttredelse, ReformClaimsTransformer(claims))
                        }

                        else -> {
                            throw IllegalStateException("Ukjent reguleringstype: $regulering")
                        }
                    }
                    logger.info("Starter transformasjon for regulering: $regId")

                    // Låsen i databasen gjør sjekken og opprettelsen/gjenopptakelsen av kjøringen atomisk, også på
                    // tvers av instanser. Status settes til KJØRER under låsen, før transformasjonen startes.
                    val startetKjoring = kjoringRepo.medLaasForNyKjoring {
                        if (kjoringRepo.harAktivKjoring()) {
                            null
                        } else {
                            val stoppetKjoring = kjoringRepo.finnStoppetKjøringForRegulering(regId)
                            if (stoppetKjoring != null) {
                                kjoringRepo.setStatusForKjøring(stoppetKjoring.id, Kjoringstatus.KJØRER)
                                stoppetKjoring.id to true
                            } else {
                                val nyKjoringId = kjoringRepo.insertAndRetrieveKjoringId(regId)
                                    ?: throw SQLException("Kunne ikke opprette kjøring for regId: $regId")
                                nyKjoringId to false
                            }
                        }
                    }

                    if (startetKjoring == null) {
                        logger.warn("Avviste kjøring av regId: $regId. En annen kjøring er aktiv eller startes nå")
                        call.respond(
                            HttpStatusCode.Conflict,
                            "Kunne ikke starte kjøring for regId: $regId. En annen kjøring er aktiv eller startes nå",
                        )
                        return@get
                    }

                    val (kjoringId, gjenopptas) = startetKjoring

                    if (gjenopptas) {
                        try {
                            transformEntities(
                                reguleringName,
                                ikrafttredelsesdato,
                                transformer,
                                KjoringContextImpl(kjoringId, komregDataSource),
                                transformationRepo,
                                kjoringRepo,
                                tilbakeføringsstatusRepo,
                                false,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Kjøringen ble satt til KJØRER under låsen, men startet aldri. Sett den tilbake så den
                            // kan gjenopptas senere, og ikke blokkerer andre kjøringer.
                            try {
                                kjoringRepo.setStatusForKjøring(kjoringId, Kjoringstatus.STOPPET)
                            } catch (revertFeil: Exception) {
                                logger.error("Kunne ikke sette kjøring $kjoringId tilbake til STOPPET", revertFeil)
                                e.addSuppressed(revertFeil)
                            }
                            throw e
                        }
                        logger.info("Gjenopptar kjøring med id: $kjoringId, og regId: $regId")

                        call.respond(
                            HttpStatusCode.OK,
                            "Gjenopptar kjøring med id: $kjoringId, og regId: $regId",
                        )
                    } else {
                        transformEntities(
                            reguleringName,
                            ikrafttredelsesdato,
                            transformer,
                            KjoringContextImpl(kjoringId, komregDataSource),
                            transformationRepo,
                            kjoringRepo,
                            tilbakeføringsstatusRepo,
                            true,
                        )

                        logger.info("Starter ny kjøring med id: $kjoringId, og regId: $regId")
                        call.respond(HttpStatusCode.OK, "Starter ny kjøring med id: $kjoringId, og regId: $regId")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    when (e) {
                        is NotFoundException -> {
                            logger.error("Not found: ${e.message}")
                            call.respond(HttpStatusCode.NotFound, "Not found exception: ${e.message}")
                        }

                        is SQLException -> {
                            logger.error("SQL exception", e)
                            call.respond(HttpStatusCode.InternalServerError, "SQL exception: ${e.message}")
                        }

                        is ReguleringAlreadyFinishedException -> {
                            logger.error("${e::class.simpleName}: ${e.message}")
                            call.respond(HttpStatusCode.Conflict, "${e::class.simpleName}: ${e.message}")
                        }

                        else -> {
                            call.respond(HttpStatusCode.InternalServerError, "Internal server error: ${e.message}")
                            logger.error("Unexpected exception: $e")
                        }
                    }
                }
            }
        }
        // Lagrer en ReformSpec og starter en kjøring av den. Spesifikasjonen valideres før den lagres.
        // Avviser med 409 med den lagrede regulerings id hvis kjøringen ikke kunne startes.
        route("/run") {
            post {
                try {
                    val spec = try {
                        call.receive<ReformSpec>()
                    } catch (e: Exception) {
                        val arsak = when (e) {
                            is BadRequestException -> e.cause?.message ?: e.message
                            is ContentTransformationException -> e.message
                            else -> throw e
                        }
                        logger.warn("Ugyldig ReformSpec: $arsak")
                        call.respond(HttpStatusCode.BadRequest, "Ugyldig ReformSpec: $arsak")
                        return@post
                    }

                    val claims = spec.compile(segmentRegistry).getOrElse { feil ->
                        logger.warn(
                            "Ugyldig ReformSpec" + feil.joinToString("\n\t- ", ":\n\t- ") { it.message }
                        )
                        call.respond(HttpStatusCode.UnprocessableEntity,
                            "Ugyldig ReformSpec" + feil.joinToString("\n\t- ", ":\n\t- ") { it.message })
                        return@post
                    }

                    val regId = UUID.randomUUID().toString()
                    if (!reguleringRepo.insertReformSpec(regId, spec)) {
                        call.respond(HttpStatusCode.InternalServerError, "Reform spec could not be created")
                        return@post
                    }

                    // Låsen i databasen gjør sjekken og opprettelsen av kjøringen atomisk, også på tvers av instanser
                    val kjoringId = try {
                        kjoringRepo.medLaasForNyKjoring {
                            if (kjoringRepo.harAktivKjoring()) null else kjoringRepo.insertAndRetrieveKjoringId(regId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Kunne ikke opprette kjøring for regId: $regId", e)
                        throw e
                    }
                    if (kjoringId == null) {
                        logger.warn("Avviste ny kjøring. Reguleringen er lagret: $regId")
                        call.respond(HttpStatusCode.Conflict, IkkeStartetKjoringDTO(regId))
                        return@post
                    }

                    try {
                        transformEntities(
                            spec.navn,
                            spec.ikrafttredelse,
                            ReformClaimsTransformer(claims),
                            KjoringContextImpl(kjoringId, komregDataSource),
                            transformationRepo,
                            kjoringRepo,
                            tilbakeføringsstatusRepo,
                            true,
                        )
                    } catch (e: Exception) {
                        try {
                            kjoringRepo.setStatusForKjøring(kjoringId, Kjoringstatus.AVBRUTT)
                        } catch (revertFeil: Exception) {
                            logger.error("Kunne ikke sette kjøring $kjoringId til AVBRUTT", revertFeil)
                            e.addSuppressed(revertFeil)
                        }
                        throw e
                    }

                    logger.info("Starter ny kjøring med id: $kjoringId, og regId: $regId")
                    call.respond(HttpStatusCode.OK, StartetKjoringDTO(kjoringId = kjoringId, reguleringId = regId))
                } catch (e: SQLException) {
                    logger.error("SQL exception", e)
                    call.respond(HttpStatusCode.InternalServerError, "SQL exception: ${e.message}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error("Unexpected exception", e)
                    call.respond(HttpStatusCode.InternalServerError, "Internal server error: ${e.message}")
                }
            }
        }
        route("/skjema") {
            post {
                try {
                    val requestBody = call.receiveText()
                    val mottakerSkjema = Json.decodeFromString(MottakerDTO.serializer(), requestBody)
                    kjoringRepo.settMottakerSkjema(mottakerSkjema.mottaker)


                    logger.info("Mottaker satt til: ${kjoringRepo.hentMottakerSkjema().mottaker}")
                    call.respond(HttpStatusCode.OK, "Mottaker satt til: ${kjoringRepo.hentMottakerSkjema().mottaker}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = "Failed to save Mottaker skjema"
                    logger.error(msg, e)
                    call.respond(HttpStatusCode.InternalServerError, msg)
                }
            }
        }
        route("/is-running"){
            get{
                try {
                    val hasActiveKjoring = kjoringRepo.getKjoringer().any {
                        it.status == Kjoringstatus.KJØRER ||
                        it.status == Kjoringstatus.STARTET_TILBAKEFØRING ||
                        it.status == Kjoringstatus.IKKE_TILBAKEFØRT
                    }
                    call.respond(HttpStatusCode.OK, hasActiveKjoring)
                } catch (e: CancellationException) {
                    throw e
                } catch (ex: Exception){
                    val msg = "Failed to get is-running status"
                    logger.error(msg, ex)
                    call.respond(HttpStatusCode.InternalServerError, msg)
                }
            }
        }
    }
}

@Serializable
data class MottakerDTO(
    val mottaker: Mottaker
)
@Serializable
sealed interface RunResponse {
    val reguleringId: String
}

@Serializable
data class IkkeStartetKjoringDTO(override val reguleringId: String) : RunResponse

@Serializable
data class StartetKjoringDTO(
    val kjoringId: Int,
    override val reguleringId: String,
) : RunResponse

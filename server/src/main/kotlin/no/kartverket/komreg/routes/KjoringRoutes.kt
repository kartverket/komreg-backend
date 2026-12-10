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

                    avbrytKjoringHvisOppsettFeiler(kjoringId, kjoringRepo, logger) {
                        transformEntities(
                            reguleringName,
                            ikrafttredelsesdato,
                            transformer,
                            KjoringContextImpl(kjoringId, komregDataSource),
                            transformationRepo,
                            kjoringRepo,
                            tilbakeføringsstatusRepo,
                            !gjenopptas,
                        )
                    }

                    val melding = if (gjenopptas) {
                        "Gjenopptar kjøring med id: $kjoringId, og regId: $regId"
                    } else {
                        "Starter ny kjøring med id: $kjoringId, og regId: $regId"
                    }
                    logger.info(melding)
                    call.respond(HttpStatusCode.OK, melding)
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
                            if (kjoringRepo.harAktivKjoring()) {
                                null
                            } else {
                                kjoringRepo.insertAndRetrieveKjoringId(regId)
                                    ?: throw SQLException("Kunne ikke opprette kjøring for regId: $regId")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Kunne ikke opprette kjøring for regId: $regId", e)
                        call.respond(HttpStatusCode.InternalServerError, IkkeStartetKjoringDTO(regId))
                        return@post
                    }
                    if (kjoringId == null) {
                        logger.warn("Avviste ny kjøring. Reguleringen er lagret: $regId")
                        call.respond(HttpStatusCode.Conflict, IkkeStartetKjoringDTO(regId))
                        return@post
                    }

                    avbrytKjoringHvisOppsettFeiler(kjoringId, kjoringRepo, logger) {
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
                    call.respond(HttpStatusCode.OK, kjoringRepo.harAktivKjoring())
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
/**
 * Kjører [startTransformasjon] (et kall til [transformEntities]) for en kjøring som allerede er satt til KJØRER under
 * låsen i [KjoringRepo.medLaasForNyKjoring]. Hvis kallet kaster, settes kjøringen til AVBRUTT og unntaket kastes videre.
 *
 * Et unntak her betyr at oppsettet feilet før transformasjonen ble startet. [transformEntities] gjør bare oppsett
 * synkront. Alt arbeid som endrer databasen, som opprettelse av tilbakeføringsstatus og selve transformasjonen, gjøres i
 * en egen jobb som startes med `CoroutineScope(...).launch` i `runAndWriteTransformations` i TransformationService.kt.
 * Den jobben er ikke startet når oppsettet feiler. Feil inne i jobben når heller ikke hit, så de håndteres ikke her.
 *
 * Uten statusendring ville kjøringen stått som KJØRER for alltid, og [KjoringRepo.harAktivKjoring] ville avvist alle nye
 * kjøringer, for alle reguleringer.
 *
 * For en ny kjøring er ingenting gjort, og et nytt kall til `GET /run/{regId}` starter en ny kjøring. Hvis kjøringen
 * var STOPPET og skulle gjenopptas, kan tidligere forsøk ha gjort arbeid. Når den settes til AVBRUTT, finner
 * [KjoringRepo.finnStoppetKjøringForRegulering] den ikke lenger. Et nytt kall til `GET /run/{regId}` starter da en ny
 * kjøring fra begynnelsen i stedet for å fortsette den gamle. Skal den gamle kjøringen gjenopptas, må den settes
 * tilbake til STOPPET manuelt.
 */
private inline fun avbrytKjoringHvisOppsettFeiler(
    kjoringId: Int,
    kjoringRepo: KjoringRepo,
    logger: Logger,
    startTransformasjon: () -> Unit,
) {
    try {
        startTransformasjon()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        try {
            kjoringRepo.setStatusForKjøring(kjoringId, Kjoringstatus.AVBRUTT)
        } catch (revertFeil: Exception) {
            logger.error("Kunne ikke sette kjøring $kjoringId til AVBRUTT", revertFeil)
            e.addSuppressed(revertFeil)
        }
        throw e
    }
}

@Serializable
data class IkkeStartetKjoringDTO(val reguleringId: String)

@Serializable
data class StartetKjoringDTO(
    val kjoringId: Int,
    val reguleringId: String,
)

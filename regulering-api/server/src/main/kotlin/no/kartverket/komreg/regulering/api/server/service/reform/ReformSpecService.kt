package no.kartverket.komreg.regulering.api.server.service.reform

import arrow.core.Either
import arrow.core.EitherNel
import arrow.core.NonEmptyList
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.kartverket.komreg.integration.spi.Ident
import no.kartverket.komreg.integration.spi.KommuneService
import no.kartverket.komreg.regulering.reform.format.CompileErr
import no.kartverket.komreg.regulering.reform.format.FormatErr
import no.kartverket.komreg.regulering.reform.format.JsonPath
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import no.kartverket.komreg.regulering.reform.format.Resolved
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.compile
import no.kartverket.komreg.regulering.reform.format.resolve
import no.kartverket.komreg.routes.LegacyRegulering
import no.kartverket.komreg.routes.Umappbar
import no.kartverket.komreg.routes.toReguleringDTO
import no.kartverket.komreg.transformation.reform.ReformClaims
import no.kartverket.komreg.transformation.reform.ReformOp

/**
 * Kjeden fra [ReformSpec] til [LegacyRegulering]: `resolve` → `ReformClaims.validate` → `validateDomain` →
 * `validateData` → `toReguleringDTO`. Kjeden stopper etter første steg som feiler, og hvert steg rapporterer
 * alle sine feil med JSON-stier. Ingenting lagres, og alt avledes på nytt ved hvert kall, siden dataene fra
 * [kommuneService] kan endre seg.
 *
 * @param dataKommuneService brukes av datareglene, som ikke trenger kommunevåpen.
 */
class ReformSpecService(
    private val registry: SegmentRegistry,
    private val kommuneService: KommuneService,
    private val dataKommuneService: KommuneService = kommuneService,
) {
    /** Alle feil fra det første steget som feiler, eller en tom liste hvis specen er gyldig. */
    suspend fun validate(spec: ReformSpec): List<ReformFeil> =
        derive(VALIDATION_ID, spec).fold({ it.toList() }, { emptyList() })

    /** Som [validate], men uten DTO-steget. */
    suspend fun validateNonDto(spec: ReformSpec): List<ReformFeil> =
        compile(spec).fold({ it.toList() }, { emptyList() })

    /** Den avledede [LegacyRegulering] med [id] som DTO-id, eller feilene fra det første steget som feiler. */
    suspend fun regulering(id: Int, spec: ReformSpec): Either<NonEmptyList<ReformFeil>, LegacyRegulering> =
        derive(id.toString(), spec)

    private suspend fun derive(id: String, spec: ReformSpec): Either<NonEmptyList<ReformFeil>, LegacyRegulering> = either {
        val claims = compile(spec).bind()
        claims.toReguleringDTO(id, spec.navn, spec.ikrafttredelse, kommuneService).getOrElse { errs ->
            // resolve er ren og lyktes allerede i compile, så stiene slås opp først når DTO-steget feiler
            val resolved = spec.resolve(registry).mapLeft { it.map { err -> CompileErr.Format(err).toFeil() } }.bind()
            raise(errs.map { it.toFeil(resolved) })
        }
    }

    private suspend fun compile(spec: ReformSpec): EitherNel<ReformFeil, ReformClaims> =
        spec.compile(registry, dataKommuneService).mapLeft { errs -> errs.map { it.toFeil() } }

    private companion object {
        const val VALIDATION_ID = "validering"
    }
}

/** Leser en spec fra JSON. Formfeil (ukjent `op`, manglende felt og lignende) blir en [ReformSteg.FORM]-feil. */
fun Json.parseReformSpec(text: String): Either<ReformFeil, ReformSpec> =
    try {
        decodeFromString(ReformSpec.serializer(), text).right()
    } catch (e: SerializationException) {
        e.toFormFeil().left()
    } catch (e: IllegalArgumentException) {
        e.toFormFeil().left()
    }

private val pathInMessage = Regex("""path: (\$\S*)""")

private fun Exception.toFormFeil(): ReformFeil {
    val message = message ?: "Ugyldig JSON"
    return ReformFeil(
        sti = pathInMessage.find(message)?.groupValues?.get(1) ?: JsonPath.Root.value,
        steg = ReformSteg.FORM,
        kode = "InvalidShape",
        melding = message.lineSequence().first().take(300),
    )
}

private fun CompileErr.toFeil(): ReformFeil = when (this) {
    is CompileErr.Format -> {
        val format = err
        ReformFeil(
            sti = format.path.value,
            steg = ReformSteg.FORMAT,
            kode = code,
            melding = message,
            flereSti = if (format is FormatErr.KeptAndConsumed) listOf(format.sourcePath.value) else emptyList(),
        )
    }
    is CompileErr.Claims -> feil(ReformSteg.KONFLIKT, paths)
    is CompileErr.Domain -> feil(ReformSteg.DOMENE, paths)
    is CompileErr.Data -> feil(ReformSteg.DATA, paths)
}

private fun CompileErr.feil(steg: String, paths: List<JsonPath>) = ReformFeil(
    sti = paths.firstOrNull()?.value ?: JsonPath.Root.value,
    steg = steg,
    kode = code,
    melding = message,
    hint = hint,
    flereSti = paths.drop(1).map { it.value },
)

private fun Umappbar.toFeil(resolved: Resolved) = resolved.feil(
    steg = ReformSteg.BRO,
    kode = this::class.simpleName!!,
    melding = melding,
    hint = null,
    ops = when (this) {
        is Umappbar.IngenDtoEkvivalent -> ops
        is Umappbar.FinnesIkke -> resolved.ops.filter { nøkkel in it.keys() }
        is Umappbar.UgyldigPayload -> resolved.ops.filter { mål in it.keys() }
        is Umappbar.UlikTransformasjon -> (mangler + ekstra).toList()
    },
)

private fun Resolved.feil(steg: String, kode: String, melding: String, hint: String?, ops: Collection<ReformOp>): ReformFeil {
    val paths = ops.flatMap { origins[it].orEmpty() }.distinct().map { it.value }
    return ReformFeil(
        sti = paths.firstOrNull() ?: JsonPath.Root.value,
        steg = steg,
        kode = kode,
        melding = melding,
        hint = hint,
        flereSti = paths.drop(1),
    )
}

private fun ReformOp.keys(): List<Ident.NonEmpty> = when (this) {
    is ReformOp.Create -> listOf(target)
    is ReformOp.Derive -> listOf(target, from)
    is ReformOp.Move -> listOf(source, target)
    is ReformOp.Retire -> listOfNotNull(source, successor)
    is ReformOp.RetireTo -> listOf(source, target)
}

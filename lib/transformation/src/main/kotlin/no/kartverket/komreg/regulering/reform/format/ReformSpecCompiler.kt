package no.kartverket.komreg.regulering.reform.format

import arrow.core.EitherNel
import arrow.core.raise.either
import no.kartverket.komreg.integration.spi.KommuneService
import no.kartverket.komreg.regulering.reform.rules.DataErr
import no.kartverket.komreg.regulering.reform.rules.DomainErr
import no.kartverket.komreg.regulering.reform.rules.validateData
import no.kartverket.komreg.regulering.reform.rules.validateDomain
import no.kartverket.komreg.transformation.reform.ReformClaims
import no.kartverket.komreg.transformation.reform.ReformErr
import no.kartverket.komreg.transformation.reform.ReformOp

/** Første steg som feilet i [compile]. Alle feil fra steget rapporteres. */
sealed interface CompileErr {
    val message: String

    /** Stabil feilkode, brukt av klienter. */
    val code: String

    val hint: String? get() = null

    data class Format(val err: FormatErr) : CompileErr {
        override val message get() = err.message
        override val code get() = err.code
    }

    data class Claims(val err: ReformErr, val paths: List<JsonPath>) : CompileErr {
        override val message get() = err.message
        override val code get() = err::class.simpleName!!
    }

    data class Domain(val err: DomainErr, val paths: List<JsonPath>) : CompileErr {
        override val message get() = err.message
        override val code get() = err.rule
        override val hint get() = err.hint
    }

    data class Data(val err: DataErr, val paths: List<JsonPath>) : CompileErr {
        override val message get() = err.message
        override val code get() = err.rule
        override val hint get() = err.hint
    }
}

/**
 * Kjeden fra [ReformSpec] til [ReformClaims]: `resolve` → `ReformClaims.validate` → `validateDomain` →
 * `validateData`. Kjeden stopper etter første steg som feiler.
 *
 * `validateData` er det eneste steget som trenger kommuner, og hoppes over hvis [kommuneService] er `null`.
 */
suspend fun ReformSpec.compile(
    registry: SegmentRegistry,
    kommuneService: KommuneService? = null,
): EitherNel<CompileErr, ReformClaims> = either {
    val resolved = resolve(registry).mapLeft { errs -> errs.map { CompileErr.Format(it) } }.bind()
    fun paths(ops: List<ReformOp>): List<JsonPath> = ops.mapNotNull(resolved.origins::get).flatten().distinct()

    val claims = ReformClaims.validate(resolved.ops)
        .mapLeft { errs -> errs.map { err -> CompileErr.Claims(err, paths(err.ops)) } }
        .bind()
    claims.validateDomain(registry).mapLeft { errs -> errs.map { err -> CompileErr.Domain(err, paths(err.ops)) } }.bind()
    if (kommuneService != null) {
        claims.validateData(kommuneService).mapLeft { errs -> errs.map { err -> CompileErr.Data(err, paths(err.ops)) } }.bind()
    }
    claims
}

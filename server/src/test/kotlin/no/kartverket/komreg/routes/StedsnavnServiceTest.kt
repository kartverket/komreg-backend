package no.kartverket.komreg.routes

import io.kotest.core.spec.style.AnnotationSpec
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import no.kartverket.komreg.core.domain.Id
import no.kartverket.komreg.integration.spi.Entity
import no.kartverket.komreg.integration.spi.Ident
import no.kartverket.komreg.integration.spi.Transformation
import no.kartverket.komreg.regulering.reform.domain.type.NumberingScheme
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.v1
import no.kartverket.komreg.repositories.Kjoring
import no.kartverket.komreg.repositories.KjoringRepo
import no.kartverket.komreg.repositories.Kjoringstatus
import no.kartverket.komreg.repositories.Mottaker
import no.kartverket.komreg.repositories.ReguleringRepo
import no.kartverket.komreg.repositories.TransformationRepo
import no.kartverket.komreg.services.StedsnavnService
import no.kartverket.komreg.services.medUendredeKilder
import no.statkart.matrikkel.komreg.model.Matrikkeltyper
import java.io.StringWriter
import java.util.Date
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StedsnavnServiceTest : AnnotationSpec() {
    private val dato = LocalDate(2025, 1, 1)
    private val reguleringRepo = mockk<ReguleringRepo>()
    private val kjoringRepo = mockk<KjoringRepo>()
    private val service = StedsnavnService(
        reguleringRepo,
        kjoringRepo,
        mockk<TransformationRepo>(),
        runBlocking { SegmentRegistry.v1(NumberingScheme.Production) },
    )

    @Test
    fun `parameterfil for legacy-regulering`() {
        val regulering = LegacyRegulering(
            id = "regId",
            navn = "Legacy",
            dato = dato,
            endringer = listOf(
                EndringDTO(
                    id = "endringId",
                    navn = "Endring",
                    type = "fylke",
                    utgåendeFylker = emptyList(),
                    utgåendeKommuner = emptyList(),
                    nyeFylker = listOf(FylkeDTO("Nytt fylke", "31")),
                    nyeKommuner = listOf(kommuneDto("Ny kommune", "03", "03")),
                    transformasjoner = listOf(
                        FylkeTransformasjonDTO(FraEnTilMangeDTO("30", listOf("31"))),
                        KommuneTransformasjonDTO(
                            fylkesnummer = FraEnTilMangeDTO("03", listOf("03")),
                            kommuneløpenummer = FraEnTilMangeDTO("01", listOf("03")),
                        ),
                    ),
                ),
            ),
        )

        assertEquals(
            listOf(
                "DT\t2025-01-01",
                "NF\t31\tNytt fylke",
                "NK\t0303\tNy kommune",
                "AN\t<<JSON her>>",
                "UK\t0301\t0303",
                "UF\t30",
            ),
            parameterfil(regulering),
        )
    }

    @Test
    fun `parameterfil for reform-regulering`() {
        val regulering = reformSpec(
            // Fylke 30 blir fylke 31
            """{ "op": "merge", "kind": "county", "from": ["30"], "into": ["31"] }""",
            """{ "op": "create", "kind": "county", "key": "31", "payload": { "navn": "Nytt fylke" } }""",
            // Kommune 0301 og 0302 slås sammen til 0303
            """{ "op": "merge", "kind": "municipality", "from": [["03", "01"], ["03", "02"]], "into": ["03", "03"] }""",
            """{ "op": "create", "kind": "municipality", "key": ["03", "03"], "payload": ${kommunePayload("Ny kommune")} }""",
            // Kommune 0401 deles i 0402 og 0403, med 0402 som etterfølger
            """{ "op": "split", "kind": "municipality", "key": ["04", "01"], "successor": ["04", "02"] }""",
            """{ "op": "create", "kind": "municipality", "key": ["04", "02"], "derivedFrom": ["04", "01"], "payload": ${kommunePayload("Del en")} }""",
            """{ "op": "create", "kind": "municipality", "key": ["04", "03"], "derivedFrom": ["04", "01"], "payload": ${kommunePayload("Del to")} }""",
        )

        assertEquals(
            listOf(
                "DT\t2025-01-01",
                "NF\t31\tNytt fylke",
                "NK\t0303\tNY KOMMUNE",
                "NK\t0402\tDEL EN",
                "NK\t0403\tDEL TO",
                "AN\t<<JSON her>>",
                "UK\t0301\t0303",
                "UK\t0302\t0303",
                "UK\t0401\t0402",
                "UF\t30",
            ),
            parameterfil(regulering),
        )
    }

    @Test
    fun `reform-regulering uten regler gir bare DT og AN`() {
        val regulering = reformSpec()

        assertEquals(listOf("DT\t2025-01-01", "AN\t<<JSON her>>"), parameterfil(regulering))
    }

    @Test
    fun `reform-regulering avviser Move av kommune`() {
        val regulering = reformSpec(
            """{ "op": "move", "kind": "municipality", "key": ["03", "01"], "to": ["03", "02"] }""",
        )

        val feil = assertFailsWith<IllegalStateException> { parameterfil(regulering) }
        assertContains(feil.message!!, "Kommune kan ikke flyttes")
    }

    @Test
    fun `reform-regulering avviser ugyldig kommune-payload`() {
        val regulering = reformSpec(
            """{ "op": "create", "kind": "municipality", "key": ["03", "03"], "payload": { "navn": "Feil" } }""",
        )

        val feil = assertFailsWith<IllegalStateException> { parameterfil(regulering) }
        assertContains(feil.message!!, "Ugyldig regulering")
    }

    @Test
    fun `utskilt veg gir identitetsrad for kilden som står uendret`() {
        val kilde = veg(571123530)
        val utskilt = Transformation(Id(Matrikkeltyper.Veg, 6518719274), kilde, Ident.Empty)

        assertEquals(
            listOf(utskilt, Transformation(kilde.id, kilde, kilde.ident)),
            runBlocking { flowOf(utskilt).medUendredeKilder().toList() },
        )
    }

    @Test
    fun `kilde med egen rad og rader uten avledning endres ikke`() {
        val kilde = veg(1)
        val rader = listOf(
            Transformation(Id(Matrikkeltyper.Veg, 2), kilde, Ident.Empty),
            Transformation(kilde.id, kilde, null),
            Transformation(veg(3).id, veg(3), null),
        )

        assertEquals(rader, runBlocking { rader.asFlow().medUendredeKilder().toList() })
    }

    private fun veg(id: Long) = Entity(Id(Matrikkeltyper.Veg, id), Ident.Empty)

    private fun parameterfil(regulering: Regulering): List<String> = runBlocking {
        every { reguleringRepo.getReguleringById("regId") } returns regulering
        every { kjoringRepo.getKjoring(1) } returns
            Kjoring(1, "regId", Date(), null, Kjoringstatus.FERDIG, Mottaker.DB_MATRIKKEL_MOTTAKER1)

        val writer = StringWriter()
        service.createParameterWriter(1)!!.invoke(writer)
        writer.toString().lines().filter { it.isNotEmpty() }
    }

    private fun reformSpec(vararg operasjoner: String): ReformSpec = Json.decodeFromString(
        ReformSpec.serializer(),
        """{ "navn": "Reform", "ikrafttredelse": "$dato", "operasjoner": [ ${operasjoner.joinToString()} ] }""",
    )

    private fun kommunePayload(navn: String) =
        """{ "navn": "$navn", "koordinatsystem": "UTM32", "senterpunkt": { "x": 230000.0, "y": 6630000.0 }, "kommunevapen": "iVBORw0KGgo=" }"""

    private fun kommuneDto(navn: String, fylkesnummer: String, kommunenummer: String) = KommuneDTO(
        navn = navn,
        fylkesnummer = fylkesnummer,
        kommunenummer = kommunenummer,
        gyldigTilDato = null,
        koordinatsystem = KoordinatsystemDTO.UTM33,
        senterpunkt = KoordinatDTO(0.0, 0.0),
        nedsattKonsesjonsgrense = false,
        godkjenteGardsnumre = emptyList(),
        adresse = null,
        standardRekvirent = null,
        kommunevapen = "",
    )
}

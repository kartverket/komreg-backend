package no.kartverket.komreg.routes

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.testing.testApplication
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import no.kartverket.komreg.jsonSerializer
import no.kartverket.komreg.regulering.reform.domain.type.NumberingScheme
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.v1
import no.kartverket.komreg.repositories.Kjoring
import no.kartverket.komreg.repositories.KjoringRepo
import no.kartverket.komreg.repositories.Kjoringstatus
import no.kartverket.komreg.repositories.Mottaker
import no.kartverket.komreg.repositories.ReguleringRepo
import no.kartverket.komreg.services.ReguleringService
import no.kartverket.komreg.services.transformEntities
import java.sql.SQLException
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals

class KjoringRoutesTest {
    private val regId = "reg-1"
    private val segmentRegistry = runBlocking { SegmentRegistry.v1(NumberingScheme.Production) }

    private val reguleringService = mockk<ReguleringService> {
        every { getOrThrowRegulering(regId) } returns ReformSpec("Test", LocalDate(2027, 1, 1), emptyList())
    }

    private fun kjoringRepo(laasOk: Boolean, harAktivKjoring: Boolean) = mockk<KjoringRepo>(relaxed = true) {
        every { medLaasForNyKjoring<Any?>(any()) } answers {
            if (laasOk) firstArg<() -> Any?>().invoke() else null
        }
        every { harAktivKjoring() } returns harAktivKjoring
        every { finnStoppetKjøringForRegulering(regId) } returns
            Kjoring(7, regId, Date(), null, Kjoringstatus.STOPPET, Mottaker.DB_MATRIKKEL_MOTTAKER1)
    }

    private fun getRun(kjoringRepo: KjoringRepo): HttpStatusCode {
        var status: HttpStatusCode? = null
        testApplication {
            application {
                kjoringroutes(
                    mockk(), kjoringRepo, mockk(), reguleringService, mockk(), mockk(), segmentRegistry,
                )
            }
            status = client.get("/run/$regId").status
        }
        return status!!
    }

    private fun reguleringRepo() = mockk<ReguleringRepo>(relaxed = true) {
        every { insertReformSpec(any(), any()) } returns true
    }

    private val reformSpecJson = """{"navn":"Test","ikrafttredelse":"2027-01-01","operasjoner":[]}"""

    private fun postRun(kjoringRepo: KjoringRepo, reguleringRepo: ReguleringRepo): Pair<HttpStatusCode, String> {
        var result: Pair<HttpStatusCode, String>? = null
        testApplication {
            application {
                install(ContentNegotiation) {
                    json(jsonSerializer())
                }
                kjoringroutes(
                    mockk(), kjoringRepo, mockk(), reguleringService, reguleringRepo, mockk(), segmentRegistry,
                )
            }
            val response = client.post("/run") {
                contentType(ContentType.Application.Json)
                setBody(reformSpecJson)
            }
            result = response.status to response.bodyAsText()
        }
        return result!!
    }

    private fun medFeilendeTransformasjon(block: () -> Unit) {
        mockkStatic("no.kartverket.komreg.services.TransformationServiceKt")
        try {
            every {
                transformEntities(any(), any(), any(), any(), any(), any(), any(), any())
            } throws IllegalStateException("oppsett feilet")
            block()
        } finally {
            unmockkStatic("no.kartverket.komreg.services.TransformationServiceKt")
        }
    }

    @Test
    fun `GET run setter gjenopptatt kjoring til AVBRUTT naar transformasjonen feiler`() = medFeilendeTransformasjon {
        val kjoringRepo = kjoringRepo(laasOk = true, harAktivKjoring = false)

        assertEquals(HttpStatusCode.InternalServerError, getRun(kjoringRepo))
        verifyOrder {
            kjoringRepo.setStatusForKjøring(7, Kjoringstatus.KJØRER)
            kjoringRepo.setStatusForKjøring(7, Kjoringstatus.AVBRUTT)
        }
    }

    @Test
    fun `GET run setter ny kjoring til AVBRUTT naar transformasjonen feiler`() = medFeilendeTransformasjon {
        val kjoringRepo = kjoringRepo(laasOk = true, harAktivKjoring = false)
        every { kjoringRepo.finnStoppetKjøringForRegulering(regId) } returns null
        every { kjoringRepo.insertAndRetrieveKjoringId(regId) } returns 8

        assertEquals(HttpStatusCode.InternalServerError, getRun(kjoringRepo))
        verify { kjoringRepo.setStatusForKjøring(8, Kjoringstatus.AVBRUTT) }
    }

    @Test
    fun `GET run svarer 409 og endrer ingen kjoring naar en annen kjoring er aktiv`() {
        val kjoringRepo = kjoringRepo(laasOk = true, harAktivKjoring = true)

        assertEquals(HttpStatusCode.Conflict, getRun(kjoringRepo))
        verify(exactly = 0) { kjoringRepo.setStatusForKjøring(any(), any()) }
        verify(exactly = 0) { kjoringRepo.insertAndRetrieveKjoringId(any()) }
    }

    @Test
    fun `GET run svarer 409 og endrer ingen kjoring naar laasen holdes av en annen instans`() {
        val kjoringRepo = kjoringRepo(laasOk = false, harAktivKjoring = false)

        assertEquals(HttpStatusCode.Conflict, getRun(kjoringRepo))
        verify(exactly = 0) { kjoringRepo.setStatusForKjøring(any(), any()) }
        verify(exactly = 0) { kjoringRepo.insertAndRetrieveKjoringId(any()) }
    }

    @Test
    fun `POST run svarer 500 med reguleringId naar medLaasForNyKjoring kaster SQLException`() {
        val kjoringRepo = mockk<KjoringRepo>(relaxed = true) {
            every { medLaasForNyKjoring<Any?>(any()) } throws SQLException("låsing feilet")
        }
        val lagretId = slot<String>()
        val reguleringRepo = mockk<ReguleringRepo> {
            every { insertReformSpec(capture(lagretId), any()) } returns true
        }

        val (status, body) = postRun(kjoringRepo, reguleringRepo)

        assertEquals(HttpStatusCode.InternalServerError, status)
        assertEquals(IkkeStartetKjoringDTO(lagretId.captured), jsonSerializer().decodeFromString(body))
        verify(exactly = 0) { kjoringRepo.setStatusForKjøring(any(), any()) }
    }

    @Test
    fun `POST run svarer 500 med reguleringId naar transformasjonsoppsett feiler`() =
        medFeilendeTransformasjon {
            val kjoringRepo = kjoringRepo(laasOk = true, harAktivKjoring = false)
            every { kjoringRepo.insertAndRetrieveKjoringId(any()) } returns 8
            val lagretId = slot<String>()
            val reguleringRepo = mockk<ReguleringRepo> {
                every { insertReformSpec(capture(lagretId), any()) } returns true
            }

            val (status, body) = postRun(kjoringRepo, reguleringRepo)

            assertEquals(HttpStatusCode.InternalServerError, status)
            assertEquals(IkkeStartetKjoringDTO(lagretId.captured), jsonSerializer().decodeFromString(body))
            verify { kjoringRepo.setStatusForKjøring(8, Kjoringstatus.AVBRUTT) }
        }

    @Test
    fun `POST run svarer 409 naar en annen kjoring er aktiv`() {
        val kjoringRepo = kjoringRepo(laasOk = true, harAktivKjoring = true)
        val reguleringRepo = reguleringRepo()

        val (status, _) = postRun(kjoringRepo, reguleringRepo)

        assertEquals(HttpStatusCode.Conflict, status)
        verify(exactly = 0) { kjoringRepo.setStatusForKjøring(any(), any()) }
        verify(exactly = 0) { kjoringRepo.insertAndRetrieveKjoringId(any()) }
    }
}

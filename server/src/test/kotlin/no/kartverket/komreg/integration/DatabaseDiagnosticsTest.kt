package no.kartverket.komreg.integration

import io.kotest.core.spec.style.AnnotationSpec
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DatabaseDiagnosticsTest : AnnotationSpec() {

    private val brokenDataSource = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(DataSource::class.java),
    ) { _, _, _ -> error("ingen tilkobling") } as DataSource

    @Test
    fun rapportenFeilerMedTydeligMeldingNarOppsettMangler() = runBlocking {
        val diagnostics = DatabaseDiagnostics(
            komregDataSource = brokenDataSource,
            matrikkelJdbcUrl = null,
            oracleLogins = { listOf(OracleLogin("mottaker", "bruker", "hemmelig")) },
            mottakerIDb = { "M22" },
            mottakerIBruk = { "M22" },
        )

        val report = diagnostics.run()

        assertFalse(report.ok)
        assertEquals(listOf("komreg-db", "matrikkel-db/mottaker"), report.checks.map { it.name })
        assertEquals("DB_MATRIKKEL_JDBC_URL er ikke satt", report.checks[1].error)
        assertFalse(report.toLogString().contains("hemmelig"))
    }
}

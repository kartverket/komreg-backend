package no.kartverket.komreg.repositories

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.datetime.LocalDate
import no.kartverket.komreg.jsonSerializer
import no.kartverket.komreg.routes.LegacyRegulering
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.postgresql.PostgreSQLContainer

class KjoringRepoTest {
    private fun pool(database: PostgreSQLContainer) = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = database.jdbcUrl
            username = database.username
            password = database.password
            minimumIdle = 1
        },
    )

    @Test
    fun `laas for ny kjoring er eksklusiv paa tvers av instanser og slippes etterpaa`() {
        PostgreSQLContainer("postgres:16").use { database ->
            database.start()

            // To pooler simulerer to instanser av komreg-backend
            pool(database).use { poolA ->
                pool(database).use { poolB ->
                    val instansA = KjoringRepo(poolA)
                    val instansB = KjoringRepo(poolB)

                    val resultat = instansA.medLaasForNyKjoring {
                        assertNull(instansB.medLaasForNyKjoring { "B" }, "B skal ikke få låsen mens A holder den")
                        assertNull(instansA.medLaasForNyKjoring { "A2" }, "Låsen skal heller ikke kunne tas på nytt i samme instans")
                        "A"
                    }
                    assertEquals("A", resultat)

                    assertEquals("B", instansB.medLaasForNyKjoring { "B" }, "Låsen skal være sluppet etter at A er ferdig")

                    assertThrows<IllegalStateException> { instansA.medLaasForNyKjoring { error("feil") } }
                    assertEquals("B", instansB.medLaasForNyKjoring { "B" }, "Låsen skal være sluppet også når blokken feiler")
                }
            }
        }
    }

    @Test
    fun `harAktivKjoring er sann kun for statuser som regnes som aktive`() {
        PostgreSQLContainer("postgres:16").use { database ->
            database.withDatabaseName("komreg-db")
                .withUsername("komreg-db")
                .withPassword("komreg-db")
                .start()
            flyway(database)

            pool(database).use { dataSource ->
                ReguleringRepo(dataSource, jsonSerializer())
                    .insertRegulering(LegacyRegulering("reg-1", "Test", LocalDate(2027, 1, 1), emptyList()))
                val repo = KjoringRepo(dataSource)
                repo.settMottakerSkjema(Mottaker.DB_MATRIKKEL_MOTTAKER1)

                assertFalse(repo.harAktivKjoring(), "Ingen kjøringer")

                val kjoringId = repo.insertAndRetrieveKjoringId("reg-1")!!
                Kjoringstatus.entries.forEach { status ->
                    repo.setStatusForKjøring(kjoringId, status)
                    val forventet = status in setOf(
                        Kjoringstatus.KJØRER,
                        Kjoringstatus.STARTET_TILBAKEFØRING,
                        Kjoringstatus.IKKE_TILBAKEFØRT,
                    )
                    assertEquals(forventet, repo.harAktivKjoring(), "Status $status")
                }
            }
        }
    }
}

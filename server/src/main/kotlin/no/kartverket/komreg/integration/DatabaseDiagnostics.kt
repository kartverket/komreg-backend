package no.kartverket.komreg.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class DatabaseCheck(
    val name: String,
    val ok: Boolean,
    val details: Map<String, String> = emptyMap(),
    val error: String? = null,
)

@Serializable
data class DatabaseReport(val ok: Boolean, val checks: List<DatabaseCheck>) {
    fun toLogString(): String = buildString {
        appendLine("Databaserapport (${if (ok) "OK" else "FEIL"})")
        checks.forEach { check ->
            append("  [${if (check.ok) "OK" else "FEIL"}] ${check.name}")
            if (check.details.isNotEmpty()) append(" ${check.details}")
            check.error?.let { append(" - $it") }
            appendLine()
        }
    }
}

data class OracleLogin(val name: String, val username: String?, val password: String?)

/**
 * Sjekker hva komreg-backend er koblet mot.
 */
class DatabaseDiagnostics(
    private val komregDataSource: DataSource,
    private val matrikkelJdbcUrl: String?,
    private val oracleLogins: () -> List<OracleLogin>,
    // Mottaker i komreg-db akkurat nå, og mottaker appen ble startet med. Kan avvike, se rapporten.
    private val mottakerIDb: () -> String,
    private val mottakerIBruk: () -> String?,
    private val timeoutMillis: Long = 10_000,
) {
    suspend fun run(): DatabaseReport = coroutineScope {
        val checks = (
            listOf(async { guarded("komreg-db") { komregCheck() } }) +
                oracleLogins().map { login -> async { guarded("matrikkel-db/${login.name}") { oracleCheck(login) } } }
            ).awaitAll()
        DatabaseReport(ok = checks.all { it.ok }, checks = checks)
    }

    private suspend fun guarded(name: String, block: () -> Map<String, String>): DatabaseCheck =
        try {
            DatabaseCheck(name, ok = true, details = withTimeout(timeoutMillis.milliseconds) { withContext(Dispatchers.IO) { block() } })
        } catch (e: TimeoutCancellationException) {
            DatabaseCheck(name, ok = false, error = e.message ?: "Tidsavbrudd etter ${timeoutMillis}ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DatabaseCheck(name, ok = false, error = e.message ?: e::class.simpleName)
        }

    private fun komregCheck(): Map<String, String> {
        val details = komregDataSource.connection.use { connection ->
            connection.queryRow("SELECT current_database(), current_schema()", "database", "schema")
        }
        val inDb = mottakerIDb()
        val inUse = mottakerIBruk()
        return details + mapOf(
            "mottakerIDb" to inDb,
            "mottakerIBruk" to (inUse ?: "ukjent"),
            // Mottaker leses bare ved oppstart, så et bytte krever restart av poden.
            "mottakerSynkron" to (inDb == inUse).toString(),
        )
    }

    private fun oracleCheck(login: OracleLogin): Map<String, String> {
        val url = matrikkelJdbcUrl.takeUnless { it.isNullOrBlank() } ?: error("DB_MATRIKKEL_JDBC_URL er ikke satt")
        val username = login.username.takeUnless { it.isNullOrBlank() } ?: error("Brukernavn er ikke satt")
        val password = login.password.takeUnless { it.isNullOrBlank() } ?: error("Passord er ikke satt")
        val properties = Properties().apply {
            setProperty("user", username)
            setProperty("password", password)
            setProperty("oracle.net.CONNECT_TIMEOUT", timeoutMillis.toString())
            setProperty("oracle.jdbc.ReadTimeout", timeoutMillis.toString())
        }
        return DriverManager.getConnection(url, properties).use { connection ->
            connection.queryRow(
                "SELECT sys_context('USERENV','DB_NAME'), sys_context('USERENV','SERVICE_NAME'), " +
                    "sys_context('USERENV','SESSION_USER') FROM dual",
                "database", "service", "bruker",
            ) + ("url" to url)
        }
    }

    private fun Connection.queryRow(sql: String, vararg labels: String): Map<String, String> =
        createStatement().use { statement ->
            statement.queryTimeout = (timeoutMillis / 1000).toInt().coerceAtLeast(1)
            statement.executeQuery(sql).use { rs ->
                check(rs.next()) { "Ingen rad fra databasen" }
                labels.mapIndexed { index, label -> label to (rs.getString(index + 1) ?: "") }.toMap()
            }
        }
}

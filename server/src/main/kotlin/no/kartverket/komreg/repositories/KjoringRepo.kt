package no.kartverket.komreg.repositories

import kotlinx.serialization.Serializable
import java.sql.Statement
import java.sql.Timestamp
import java.util.Date
import javax.sql.DataSource

/** Vilkårlig, men fast, nøkkel for advisory lock rundt start av nye kjøringer. */
private const val NY_KJORING_LAAS = 0x6B6F6D726567L

class KjoringRepo(
    private val dataSource: DataSource,
) {
    fun insertAndRetrieveKjoringId(reguleringId: String): Int? {
        dataSource.connection.use { connection ->
            val insertStatement = connection.prepareStatement(
                "INSERT INTO kjoring (regulering, start, status, mottaker) VALUES (?, now(), 'KJØRER', ?)",
                Statement.RETURN_GENERATED_KEYS,
            )
            insertStatement.setString(1, reguleringId)
            insertStatement.setString(2, hentMottakerSkjema().mottaker.toString())
            insertStatement.executeUpdate()

            val generatedKeys = insertStatement.generatedKeys
            return if (generatedKeys.next()) {
                generatedKeys.getInt(1)
            } else {
                null
            }
        }
    }

    fun updateKjoringEndTime(kjoringId: Int) {
        dataSource.connection.use { connection ->
            val endTime = Timestamp(System.currentTimeMillis())
            val updateStatement = connection.prepareStatement(
                "UPDATE kjoring SET slutt = ?, status = ? WHERE id = ? AND slutt IS NULL",
            )
            updateStatement.setTimestamp(1, endTime)
            updateStatement.setString(2, Kjoringstatus.FERDIG.toString())
            updateStatement.setInt(3, kjoringId)
            updateStatement.executeUpdate()
        }
    }

    fun finnStoppetKjøringForRegulering(reguleringId: String): Kjoring? {
        dataSource.connection.use { connection ->
            val preparedStatement = connection.prepareStatement(
                "SELECT * FROM kjoring WHERE regulering = ? \n" +
                    "AND status = 'STOPPET' \n" +
                    "AND slutt IS NULL \n" +
                    "ORDER BY start DESC \n" +
                    "LIMIT 1;\n",
            )

            preparedStatement.setString(1, reguleringId)
            val result = preparedStatement.executeQuery()

            return if (result.next()) {
                Kjoring(
                    id = result.getInt("id"),
                    regulering = result.getString("regulering"),
                    start = result.getTimestamp("start"),
                    stop = result.getTimestamp("slutt"),
                    status = enumValueOf<Kjoringstatus>(result.getString("status")),
                    mottaker = enumValueOf<Mottaker>(result.getString("mottaker"))
                )
            } else {
                null
            }
        }
    }

    fun setStatusForKjøring(kjoringId: Int, status: Kjoringstatus) {
        dataSource.connection.use { connection ->
            val updateStatement = connection.prepareStatement(
                "UPDATE kjoring SET status = ? WHERE id = ?",
            )

            updateStatement.setString(1, status.toString())
            updateStatement.setInt(2, kjoringId)

            updateStatement.executeUpdate()
        }
    }

    fun hentMottakerSkjema(): MottakerSkjema {
        dataSource.connection.use { connection ->

            val mottakere = mutableListOf<MottakerSkjema>()
            val preparedStatement = connection.prepareStatement("SELECT * FROM mottakerskjema")

            val result = preparedStatement.executeQuery()

            while (result.next()) {
                mottakere.add(
                    MottakerSkjema(
                        id = result.getInt("id"),
                        mottaker = enumValueOf<Mottaker>(result.getString("mottaker")),
                        isFree = result.getBoolean("isfree"),
                        created_at = result.getTimestamp("created_at"),
                        updated_at = result.getTimestamp("updated_at"),
                    )
                )
            }


            if (mottakere.all { !it.isFree }) {
                throw RuntimeException("Alle mottakere er opptatt")
            }

            return mottakere.first { it.isFree }

        }

    }

    fun settMottakerSkjema(mottaker: Mottaker) {
        dataSource.connection.use { connection ->
            try {
                connection.autoCommit = false

                val alleMottakere = connection.prepareStatement(
                    "UPDATE mottakerskjema SET isfree = FALSE, updated_at = ?"
                )
                alleMottakere.setTimestamp(1, Timestamp(System.currentTimeMillis()))
                alleMottakere.executeUpdate()

                val nyMottakerStatement = connection.prepareStatement(
                    "UPDATE mottakerskjema SET isfree = TRUE, updated_at = ? WHERE mottaker = ?"
                )

                nyMottakerStatement.setTimestamp(1, Timestamp(System.currentTimeMillis()))
                nyMottakerStatement.setString(2, mottaker.toString())
                nyMottakerStatement.executeUpdate()

                connection.commit()
            } catch (ex: Exception) {
                connection.rollback()
                throw ex
            }
        }
    }

    fun getStatusForKjoringMedReguleringsId(reguleringsId: String): List<Kjoring> {
        val kjoringer = mutableListOf<Kjoring>()
        dataSource.connection.use { connection ->
            val prepareStatement = connection.prepareStatement("SELECT * FROM kjoring WHERE regulering = ?")

            prepareStatement.setString(1, reguleringsId)

            val result = prepareStatement.executeQuery()

            while (result.next()) {
                kjoringer.add(
                    Kjoring(
                        id = result.getInt("id"),
                        regulering = result.getString("regulering"),
                        start = result.getTimestamp("start"),
                        stop = result.getTimestamp("slutt"),
                        status = enumValueOf<Kjoringstatus>(result.getString("status")),
                        mottaker = enumValueOf<Mottaker>(result.getString("mottaker"))
                    ),
                )
            }
        }

        return kjoringer
    }

    fun getKjoringer(): List<Kjoring> {
        val kjoringer = mutableListOf<Kjoring>()
        dataSource.connection.use { connection ->
            val prepareStatement = connection.prepareStatement("SELECT * FROM kjoring")

            val result = prepareStatement.executeQuery()

            while (result.next()) {
                kjoringer.add(
                    Kjoring(
                        id = result.getInt("id"),
                        regulering = result.getString("regulering"),
                        start = result.getTimestamp("start"),
                        stop = result.getTimestamp("slutt"),
                        status = enumValueOf<Kjoringstatus>(result.getString("status")),
                        mottaker = enumValueOf<Mottaker>(result.getString("mottaker"))
                    ),
                )
            }
        }

        return kjoringer
    }

    fun harAktivKjoring(): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT EXISTS (SELECT 1 FROM kjoring WHERE status IN (?, ?, ?))",
        ).use { statement ->
            statement.setString(1, Kjoringstatus.KJØRER.toString())
            statement.setString(2, Kjoringstatus.STARTET_TILBAKEFØRING.toString())
            statement.setString(3, Kjoringstatus.IKKE_TILBAKEFØRT.toString())
            statement.executeQuery().use { result -> result.next() && result.getBoolean(1) }
        }
    }

    /**
     * Kjører [block] mens en advisory lock i databasen holdes, slik at bare én instans om gangen kan starte
     * en ny kjøring. Returnerer `null` uten å kjøre [block] hvis låsen holdes av noen andre.
     *
     * Låsen er transaksjonsbundet, og slippes når transaksjonen avsluttes, også hvis connection dør.
     * [block] bruker egne connections med autocommit, så endringene er synlige for andre før låsen slippes.
     */
    fun <T> medLaasForNyKjoring(block: () -> T): T? {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val laastOk = connection.prepareStatement("SELECT pg_try_advisory_xact_lock(?)").use { statement ->
                    statement.setLong(1, NY_KJORING_LAAS)
                    statement.executeQuery().use { result -> result.next() && result.getBoolean(1) }
                }
                return if (laastOk) block() else null
            } finally {
                // Feil her skal ikke skjule resultatet av block. Låsen slippes uansett når sesjonen avsluttes.
                runCatching {
                    connection.rollback()
                    connection.autoCommit = true
                }
            }
        }
    }

    fun getKjoring(kjoringId: Int): Kjoring? {
        return dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT * FROM kjoring where id=?").use { prepareStatement ->
                prepareStatement.setInt(1, kjoringId)
                prepareStatement.executeQuery().use { result ->
                    val kjoring = if (result.next()) {
                        Kjoring(
                            id = result.getInt("id"),
                            regulering = result.getString("regulering"),
                            start = result.getTimestamp("start"),
                            stop = result.getTimestamp("slutt"),
                            status = enumValueOf<Kjoringstatus>(result.getString("status")),
                            mottaker = enumValueOf<Mottaker>(result.getString("mottaker"))
                        )
                    } else {
                        null
                    }

                    if (result.next()) {
                        null
                    } else {
                        kjoring
                    }
                }
            }
        }
    }
}

data class Kjoring(
    val id: Int,
    val regulering: String,
    val start: Date,
    val stop: Date?,
    val status: Kjoringstatus,
    val mottaker: Mottaker
)

enum class Kjoringstatus(status: String) {
    KJØRER("KJØRER"),
    STARTET_TILBAKEFØRING("STARTET_TILBAKEFØRING"),
    IKKE_TILBAKEFØRT("IKKE_TILBAKEFØRT"),
    STOPPET("STOPPET"),
    AVBRUTT("AVBRUTT"),
    TILBAKEFØRING_FEILET("TILBAKEFØRING_FEILET"),
    FULLFØRT_TILBAKEFØRING("FULLFØRT_TILBAKEFØRING"),
    FERDIG("FERDIG"),
}

data class MottakerSkjema(
    val id: Int,
    val mottaker: Mottaker,
    val isFree: Boolean,
    val created_at: Date,
    val updated_at: Date?
)

@Serializable
enum class Mottaker() {
    DB_MATRIKKEL_MOTTAKER1,
    DB_MATRIKKEL_MOTTAKER2
}

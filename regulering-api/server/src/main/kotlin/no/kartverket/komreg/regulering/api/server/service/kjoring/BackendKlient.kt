package no.kartverket.komreg.regulering.api.server.service.kjoring

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import no.kartverket.komreg.regulering.reform.format.ReformSpec

/** Klient mot `server` (backend), som kjører reguleringer. */
class BackendKlient(
    private val http: HttpClient,
    baseUrl: String,
    private val json: Json,
) {
    private val baseUrl = baseUrl.trimEnd('/')

    /** Sender [spec] til `POST /run` i backend, som lagrer den og starter en kjøring. */
    suspend fun run(spec: ReformSpec): HttpResponse =
        http.post("$baseUrl/run") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReformSpec.serializer(), spec))
        }
}

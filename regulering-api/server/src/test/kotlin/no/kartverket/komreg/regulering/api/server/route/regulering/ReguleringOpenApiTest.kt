package no.kartverket.komreg.regulering.api.server.route.regulering

import assertk.assertThat
import assertk.assertions.containsAtLeast
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.containsExactly
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import no.kartverket.komreg.core.domain.Fylke
import no.kartverket.komreg.core.domain.Kommune
import no.kartverket.komreg.integration.spi.KommuneService
import no.kartverket.komreg.regulering.api.server.openApiDocs
import no.kartverket.komreg.regulering.api.server.persistence.ReformSpecRepository
import no.kartverket.komreg.regulering.api.server.service.kjoring.BackendKlient
import no.kartverket.komreg.regulering.api.server.service.reform.ReformSpecService
import no.kartverket.komreg.regulering.reform.domain.type.NumberingScheme
import no.kartverket.komreg.regulering.reform.format.ReformSpec
import no.kartverket.komreg.regulering.reform.format.SegmentRegistry
import no.kartverket.komreg.regulering.reform.format.v1
import kotlin.test.Test

class ReguleringOpenApiTest {
    private val repository = object : ReformSpecRepository {
        override suspend fun insert(spec: ReformSpec) = error("ikke brukt")
        override suspend fun update(id: Int, spec: ReformSpec) = error("ikke brukt")
        override suspend fun find(id: Int) = error("ikke brukt")
        override suspend fun list() = error("ikke brukt")
        override suspend fun delete(id: Int) = error("ikke brukt")
    }

    private val service = ReformSpecService(
        runBlocking { SegmentRegistry.v1(NumberingScheme.Production) },
        object : KommuneService {
            override fun findAlleFylker() = emptyList<Fylke>()
            override fun findAlleKommuner() = emptyList<Kommune>()
        },
    )

    private fun JsonObject.obj(key: String) = getValue(key).jsonObject

    private fun collectRefs(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.flatMap { (key, value) ->
            if (key == "\$ref" && value is JsonPrimitive) listOf(value.content) else collectRefs(value)
        }
        is JsonArray -> element.flatMap(::collectRefs)
        else -> emptyList()
    }

    @Test
    fun `openapi-dokumentet beskriver alle endepunktene og skjemaene`() = testApplication {
        val backend = BackendKlient(client, "http://backend", Json)
        application { routing { reguleringer(Json, repository, service, backend); openApiDocs() } }
        val response = client.get("/openapi/openapi.json")
        assertThat(response.status).isEqualTo(HttpStatusCode.OK)
        val doc = Json.parseToJsonElement(response.bodyAsText()).jsonObject

        val expected = mapOf(
            "/api/reguleringer/validering" to mapOf("post" to listOf("200")),
            "/api/reguleringer" to mapOf("post" to listOf("201", "422"), "get" to listOf("200")),
            "/api/reguleringer/{id}" to mapOf(
                "get" to listOf("200", "400", "404"),
                "put" to listOf("204", "400", "404", "422"),
                "delete" to listOf("204", "400", "404"),
            ),
            "/api/reguleringer/{id}/regulering" to mapOf("get" to listOf("200", "400", "404", "422")),
            "/api/reguleringer/{id}/run" to mapOf("post" to listOf("200", "400", "404", "409", "422", "500", "502")),
        )
        val paths = doc.obj("paths")
        expected.forEach { (path, methods) ->
            methods.forEach { (method, statuses) ->
                val operation = paths.obj(path).obj(method)
                assertThat(operation.getValue("summary").jsonPrimitive.content).isNotEmpty()
                assertThat(operation.obj("responses").keys).containsAtLeast(*statuses.toTypedArray())
                assertThat(operation.getValue("tags")).isEqualTo(JsonArray(listOf(JsonPrimitive("Reguleringer"))))
                val sendsSpec = method != "get" && method != "delete" && !path.endsWith("/run")
                if (path.contains("{id}")) {
                    if (sendsSpec) {
                        assertThat(operation.getValue("parameters").jsonArray.map { it.jsonObject["name"] })
                            .containsExactly(JsonPrimitive("id"), JsonPrimitive("relaxValidation"))
                    } else {
                        assertThat(operation.getValue("parameters").jsonArray.map { it.jsonObject["name"] })
                            .containsExactly(JsonPrimitive("id"))
                    }
                }
                if (sendsSpec) {
                    assertThat(operation["requestBody"]).isNotNull()
                }
            }
        }

        val schemas = doc.obj("components").obj("schemas")
        assertThat(schemas.keys).containsAtLeast(
            "ReformSpec", "OpSpec", "AdjustOp", "MoveOp", "MergeOp", "SplitOp", "CreateOp", "SourceOpSpec", "PathSpec",
            "KeySpec", "Kind", "KommunePayload", "FylkePayload", "ValideringResultat", "ReformFeil",
            "OpprettetRegulering", "ReformSammendrag", "Regulering", "TransformasjonDTO", "StartetKjoring",
            "IkkeStartetKjoring",
        )

        val runResponses = paths.obj("/api/reguleringer/{id}/run").obj("post").obj("responses")
        listOf("200" to "StartetKjoring", "409" to "IkkeStartetKjoring").forEach { (status, schema) ->
            val ref = runResponses.obj(status).obj("content").obj("application/json").obj("schema")
                .getValue("\$ref").jsonPrimitive.content
            assertThat(ref).isEqualTo("#/components/schemas/$schema")
        }

        val unresolved = collectRefs(doc).filter { it.removePrefix("#/components/schemas/") !in schemas.keys }
        assertThat(unresolved).isEmpty()
    }
}

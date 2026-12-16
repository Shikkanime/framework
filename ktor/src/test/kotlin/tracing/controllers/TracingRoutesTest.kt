package fr.shikkanime.ktor.tracing.controllers

import fr.shikkanime.ktor.ControllerBinder
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.ktor.configureSwaggerRoute
import fr.shikkanime.ktor.configureTracingRoutes
import fr.shikkanime.ktor.defaultJson
import fr.shikkanime.ktor.pagination.PageDto
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.TracingConfig
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.impl.InMemorySpanStore
import fr.shikkanime.ktor.tracing.models.SpanKind
import fr.shikkanime.ktor.tracing.models.SpanRecord
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class TracingRoutesTest {

    @Suppress("unused")
    @RestController("/api/sample")
    class SampleController : IController {
        @GetMapping
        fun ok(): ResponseEntity<String> =
            ResponseEntity.ok("ok")
    }

    @Nested
    @DisplayName("tests for Route.configureTracingRoutes read endpoints and Swagger integration")
    inner class TracingEndpointsTests {

        @Test
        @DisplayName("should list traces, retrieve trace details, and skip recording self-reads")
        fun `should list traces, retrieve trace details, and skip recording self-reads`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                val errTraceId = TraceContext.generateTraceId()
                store.export(
                    SpanRecord(
                        traceId = errTraceId,
                        spanId = TraceContext.generateSpanId(),
                        service = "api",
                        kind = SpanKind.SERVER,
                        name = "GET /api/fail",
                        startedAt = "2026-12-10T10:05:00Z",
                        durationMs = 250L,
                        statusCode = 500,
                        errorType = "IllegalStateException"
                    )
                )

                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = store)
                    )
                    routing {
                        configureSwaggerRoute("Test API", "1.0.0")
                        configureTracingRoutes(store, path = "/internal/traces")
                        ControllerBinder.register(this, listOf(SampleController()))
                    }
                }

                val jsonClient = createClient {
                    install(ContentNegotiation) {
                        json(defaultJson)
                    }
                }

                // When
                val sampleResponse = jsonClient.get("/api/sample")
                val listResponse = jsonClient.get("/internal/traces?errorsOnly=true&page=1&size=10")
                val detailResponse = jsonClient.get("/internal/traces/$errTraceId")
                val invalidIdResponse = jsonClient.get("/internal/traces/not-valid-hex")
                val missingIdResponse = jsonClient.get(
                    "/internal/traces/${TraceContext.generateTraceId()}"
                )
                val badQueryResponse = jsonClient.get("/internal/traces?page=0")
                val swaggerResponse = jsonClient.get("/swagger")

                // Then
                assertEquals(HttpStatusCode.OK, sampleResponse.status)
                assertEquals(HttpStatusCode.OK, listResponse.status)
                val page = listResponse.body<PageDto<TraceSummaryDto>>()
                assertEquals(1L, page.totalElements)
                assertEquals(errTraceId, page.data.single().traceId)

                assertEquals(HttpStatusCode.OK, detailResponse.status)
                val detail = detailResponse.body<TraceDetailDto>()
                assertEquals(errTraceId, detail.traceId)
                assertEquals(1, detail.spans.size)

                assertEquals(HttpStatusCode.BadRequest, invalidIdResponse.status)
                assertEquals(HttpStatusCode.NotFound, missingIdResponse.status)
                assertEquals(HttpStatusCode.BadRequest, badQueryResponse.status)
                assertEquals(HttpStatusCode.OK, swaggerResponse.status)
                assertTrue(swaggerResponse.bodyAsText()
                    .isNotEmpty())

                // Only the pre-seeded trace + GET /api/sample should exist; reads under
                // /internal/traces must never generate spans even on a custom mount path.
                assertEquals(2, store.snapshot().size)
            }
    }
}

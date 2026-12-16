package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.ControllerBinder
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.InvalidParameterException
import fr.shikkanime.ktor.PathParam
import fr.shikkanime.ktor.QueryParam
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.ktor.tracing.impl.InMemorySpanStore
import fr.shikkanime.ktor.tracing.models.SpanKind
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class TracingPluginTest {

    @Serializable
    data class ItemDto(val id: Int, val label: String)

    @Suppress("unused")
    @RestController("/api/items")
    class ItemController(
        private val store: InMemorySpanStore
    ) : IController {

        @GetMapping("/{id}")
        suspend fun getItem(
            @PathParam("id") id: Int,
            @QueryParam("email", required = false) email: String?
        ): ResponseEntity<ItemDto> {
            val item = withSpan(
                name = "load-item",
                service = "api",
                exporter = store,
                attributes = mapOf("cache" to "miss", "oversized" to "x".repeat(300)),
                maxAttributeValueLength = 32
            ) {
                ItemDto(id, "Item $id")
            }
            return ResponseEntity.ok(item)
        }

        @GetMapping("/ping")
        fun ping(): String =
            "pong"

        @GetMapping("/boom")
        fun failWithSensitiveMessage(): ResponseEntity<ItemDto> =
            throw IllegalStateException("Secret token leak sk_live_123456 for user@example.com")

        @GetMapping("/bad/{id}")
        fun failValidation(@PathParam("id") id: Int): ResponseEntity<ItemDto> =
            throw InvalidParameterException("Bad input secret@example.com")
    }

    @Nested
    @DisplayName("tests for W3C traceparent propagation and CORS defaults")
    inner class PropagationTests {

        @Test
        @DisplayName("should propagate incoming traceparent and expose W3C headers on CORS")
        fun `should propagate incoming traceparent and expose W3C headers on CORS`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                val incomingTraceId = "4bf92f3577b34da6a3ce929d0e0e4736"
                val incomingSpanId = "00f067aa0ba902b7"

                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = store)
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                        get("/api/raw-context") {
                            call.respondText(call.traceContext?.traceId.orEmpty())
                        }
                    }
                }

                // When
                val response = client.get("/api/items/42?email=user@example.com") {
                    header(HttpHeaders.Origin, "https://app.shikkanime.fr")
                    header(TRACEPARENT_HEADER, "00-$incomingTraceId-$incomingSpanId-01")
                }
                val contextResponse = client.get("/api/raw-context") {
                    header(TRACEPARENT_HEADER, "00-$incomingTraceId-$incomingSpanId-01")
                }
                val preflight = client.options("/api/items/42") {
                    header(HttpHeaders.Origin, "https://app.shikkanime.fr")
                    header(HttpHeaders.AccessControlRequestMethod, "GET")
                    header(HttpHeaders.AccessControlRequestHeaders, TRACEPARENT_HEADER)
                }

                // Then
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(incomingTraceId, contextResponse.bodyAsText())
                val echoed = response.headers[TRACEPARENT_HEADER]
                assertNotNull(echoed)
                val parts = echoed!!.split('-')
                assertEquals(4, parts.size)
                assertEquals(incomingTraceId, parts[1])
                assertNotEquals(incomingSpanId, parts[2])

                val exposeHeaders = response.headers[HttpHeaders.AccessControlExposeHeaders].orEmpty()
                assertTrue(exposeHeaders.contains(TRACEPARENT_HEADER, ignoreCase = true))
                val allowHeaders = preflight.headers[HttpHeaders.AccessControlAllowHeaders].orEmpty()
                assertTrue(allowHeaders.contains(TRACEPARENT_HEADER, ignoreCase = true))
            }

        @Test
        @DisplayName("should not add traceparent when tracing is disabled")
        fun `should not add traceparent when tracing is disabled`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(enabled = false, exporter = store)
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                val response = client.get("/api/items/ping")

                // Then
                assertEquals(HttpStatusCode.OK, response.status)
                assertNull(response.headers[TRACEPARENT_HEADER])
                assertTrue(store.snapshot()
                    .isEmpty())
            }
    }

    @Nested
    @DisplayName("tests for GDPR minimization, route templates, and internal spans")
    inner class MinimizationAndSpanExportTests {

        @Test
        @DisplayName("should record matched route template without query strings and link child span")
        fun `should record matched route template without query strings and link child span`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = store)
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                val response = client.get("/api/items/99?email=private@example.com&token=secret")

                // Then
                assertEquals(HttpStatusCode.OK, response.status)
                val spans = store.snapshot()
                assertEquals(2, spans.size)

                val internalSpan = spans.first { it.kind == SpanKind.INTERNAL }
                val serverSpan = spans.first { it.kind == SpanKind.SERVER }

                assertEquals("GET /api/items/{id}", serverSpan.name)
                assertFalse(serverSpan.name.contains("99"))
                assertFalse(serverSpan.name.contains("email"))
                assertFalse(serverSpan.name.contains("secret"))
                assertEquals(200, serverSpan.statusCode)
                assertNotNull(serverSpan.responseBytes)
                assertTrue(serverSpan.responseBytes!! > 0L)

                assertEquals(serverSpan.traceId, internalSpan.traceId)
                assertEquals(serverSpan.spanId, internalSpan.parentSpanId)
                assertEquals("load-item", internalSpan.name)
                assertEquals("miss", internalSpan.attributes["cache"])
                assertEquals(32, internalSpan.attributes["oversized"]?.length)
            }

        @Test
        @DisplayName("should record UNMATCHED on 404 without leaking raw path")
        fun `should record UNMATCHED on 404 without leaking raw path`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = store)
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                val response = client.get("/unknown/user@example.com")

                // Then
                assertEquals(HttpStatusCode.NotFound, response.status)
                val serverSpan = store.snapshot()
                    .single()
                assertEquals("GET UNMATCHED", serverSpan.name)
                assertEquals(404, serverSpan.statusCode)
            }

        @Test
        @DisplayName("should record sanitized errorType without raw exception messages")
        fun `should record sanitized errorType without raw exception messages`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = store)
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                val response = client.get("/api/items/boom")

                // Then
                assertEquals(HttpStatusCode.InternalServerError, response.status)
                val serverSpan = store.snapshot()
                    .single()
                assertEquals(500, serverSpan.statusCode)
                assertEquals("IllegalStateException", serverSpan.errorType)
                assertFalse(serverSpan.toString()
                    .contains("sk_live_123456"))
                assertFalse(serverSpan.toString()
                    .contains("user@example.com"))
            }

        @Test
        @DisplayName("should exclude health endpoint and respect tail sampling on errors")
        fun `should exclude health endpoint and respect tail sampling on errors`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(
                            service = "api",
                            exporter = store,
                            sampleRate = 0.0,
                            alwaysSampleErrors = true,
                            slowThresholdMs = null
                        )
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                val health = client.get("/health")
                val ok = client.get("/api/items/7")
                val failure = client.get("/api/items/boom")

                // Then
                assertEquals(HttpStatusCode.OK, health.status)
                assertEquals(HttpStatusCode.OK, ok.status)
                assertEquals(HttpStatusCode.InternalServerError, failure.status)

                val spans = store.snapshot()
                assertEquals(1, spans.size)
                assertEquals("GET /api/items/boom", spans.single().name)
                assertEquals(500, spans.single().statusCode)
            }

        @Test
        @DisplayName("should attach validated correlationId when resolver is configured")
        fun `should attach validated correlationId when resolver is configured`() =
            testApplication {
                // Given
                val store = InMemorySpanStore()
                application {
                    configureDefaultModules(
                        tracing = TracingConfig(
                            service = "api",
                            exporter = store,
                            correlationIdResolver = { call -> call.request.headers["X-Test-Corr"] }
                        )
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController(store)))
                    }
                }

                // When
                client.get("/api/items/1") {
                    header("X-Test-Corr", "valid_corr_id")
                }
                client.get("/api/items/2") {
                    header("X-Test-Corr", "../invalid")
                }

                // Then
                val spans = store.snapshot()
                    .filter { it.kind == SpanKind.SERVER }
                assertEquals(2, spans.size)
                assertEquals("valid_corr_id", spans[0].correlationId)
                assertNull(spans[1].correlationId)
            }
    }
}

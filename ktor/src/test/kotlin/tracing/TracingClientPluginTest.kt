package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.tracing.impl.InMemorySpanStore
import fr.shikkanime.ktor.tracing.models.SpanKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TracingClientPluginTest {

    @Nested
    @DisplayName("tests for W3C header propagation and CLIENT span recording")
    inner class ClientPropagationTests {

        @Test
        @DisplayName("should propagate traceparent and tracestate from active TraceContext")
        suspend fun `should propagate traceparent and tracestate from active TraceContext`() {
            // Given
            val store = InMemorySpanStore()
            val parent = TraceContext.createRoot(correlationId = "corr_client_1")
                .copy(traceState = "shikkanime=1")
            var capturedTraceParent: String? = null
            var capturedTraceState: String? = null

            val client = HttpClient(MockEngine) {
                install(TracingClient) {
                    service = "site"
                    exporter = store
                }
                engine {
                    addHandler { request ->
                        capturedTraceParent = request.headers[TRACEPARENT_HEADER]
                        capturedTraceState = request.headers[TRACESTATE_HEADER]
                        respond("ok", HttpStatusCode.OK)
                    }
                }
            }

            // When
            withTraceContext(parent) {
                client.get("https://api.shikkanime.fr/v1/animes/42?secret=value")
            }
            client.close()

            // Then
            assertNotNull(capturedTraceParent)
            val parts = capturedTraceParent!!.split('-')
            assertEquals(parent.traceId, parts[1])
            assertNotEquals(parent.spanId, parts[2])
            assertEquals("shikkanime=1", capturedTraceState)

            val span = store.snapshot()
                .single()
            assertEquals(SpanKind.CLIENT, span.kind)
            assertEquals("site", span.service)
            assertEquals("GET api.shikkanime.fr", span.name)
            assertFalse(span.name.contains("42"))
            assertFalse(span.name.contains("secret"))
            assertEquals(parent.traceId, span.traceId)
            assertEquals(parent.spanId, span.parentSpanId)
            assertEquals(parts[2], span.spanId)
            assertEquals(200, span.statusCode)
            assertEquals("corr_client_1", span.correlationId)
        }

        @Test
        @DisplayName("should generate root traceparent when absent and keep explicit header")
        suspend fun `should generate root traceparent when absent and keep explicit header`() {
            // Given
            val explicitHeader = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            val captured = mutableListOf<String?>()

            val client = HttpClient(MockEngine) {
                install(TracingClient) {
                    service = "jobs"
                }
                engine {
                    addHandler { request ->
                        captured.add(request.headers[TRACEPARENT_HEADER])
                        respond("ok", HttpStatusCode.OK)
                    }
                }
            }

            // When
            client.get("https://example.org/one")
            client.get("https://example.org/two") {
                header(TRACEPARENT_HEADER, explicitHeader)
            }
            client.close()

            // Then
            assertNotNull(captured[0])
            assertEquals(explicitHeader, captured[1])
        }

        @Test
        @DisplayName("should record sanitized errorType when outgoing client call throws")
        suspend fun `should record sanitized errorType when outgoing client call throws`() {
            // Given
            val store = InMemorySpanStore()
            val client = HttpClient(MockEngine) {
                install(TracingClient) {
                    service = "site"
                    exporter = store
                }
                engine {
                    addHandler { _ ->
                        throw IllegalStateException("Sensitive downstream message token=xyz")
                    }
                }
            }

            // When
            val thrown = assertThrows<IllegalStateException> {
                client.get("https://api.shikkanime.fr/fail")
            }
            client.close()

            // Then
            assertTrue(thrown.message!!.contains("Sensitive"))
            val span = store.snapshot()
                .single()
            assertEquals("IllegalStateException", span.errorType)
            assertNull(span.statusCode)
            assertFalse(span.toString()
                .contains("token=xyz"))
        }
    }
}

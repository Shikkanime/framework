package fr.shikkanime.monitoring.impl

import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringBatchPayload
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class HttpMonitoringExporterTest {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private fun sampleMetric(route: String = "/v1/healthcheck"): HttpRequestMetric =
        HttpRequestMetric(
            service = "api",
            environment = "prod",
            timestamp = "2026-12-16T12:00:00Z",
            method = "GET",
            route = route,
            statusCode = 200,
            durationMs = 12L,
            durationNanos = 12_000_000L,
            requestBytes = 0L,
            responseBytes = 128L
        )

    @Nested
    @DisplayName("tests for asynchronous batch pushing, retries, and graceful flush")
    inner class PushExporterTests {

        @Test
        @DisplayName("should push batched MonitoringBatchPayload with auth header and retry transient 503")
        fun `should push batched MonitoringBatchPayload with auth header and retry transient 503`() {
            // Given
            val attempts = AtomicInteger(0)
            val receivedAuthHeaders = CopyOnWriteArrayList<String?>()
            val receivedPayloads = CopyOnWriteArrayList<MonitoringBatchPayload>()

            val client = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        receivedAuthHeaders.add(request.headers[HttpHeaders.Authorization])
                        val attempt = attempts.incrementAndGet()
                        if (attempt == 1) {
                            respond("busy", HttpStatusCode.ServiceUnavailable)
                        } else {
                            val body = (request.body as TextContent).text
                            receivedPayloads.add(json.decodeFromString(body))
                            respond("accepted", HttpStatusCode.Accepted)
                        }
                    }
                }
            }

            val exporter = HttpMonitoringExporter(
                HttpMonitoringExporterConfig(
                    endpointUrl = "https://collector.shikkanime.fr/ingest",
                    service = "api",
                    environment = "prod",
                    apiKey = "secret-token-123",
                    maxBatchSize = 2,
                    flushIntervalMs = 200L,
                    maxRetries = 1,
                    retryBackoffMs = 10L,
                    httpClient = client
                )
            )

            // When
            exporter.exportRequest(sampleMetric("/v1/a"))
            exporter.exportRequest(sampleMetric("/v1/b"))
            exporter.close()
            client.close()

            // Then
            assertEquals(2, attempts.get())
            assertTrue(receivedAuthHeaders.all { it == "Bearer secret-token-123" })
            val batch = receivedPayloads.single()
            assertEquals(MonitoringBatchPayload.CURRENT_SCHEMA_VERSION, batch.schemaVersion)
            assertEquals("api", batch.service)
            assertEquals(listOf("/v1/a", "/v1/b"), batch.requests.map(HttpRequestMetric::route))
            assertEquals(0L, exporter.droppedCount)
        }
    }
}

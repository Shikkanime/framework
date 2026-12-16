package fr.shikkanime.monitoring

import fr.shikkanime.ktor.ControllerBinder
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.PathParam
import fr.shikkanime.ktor.PostMapping
import fr.shikkanime.ktor.RequestBody
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.ktor.tracing.TRACEPARENT_HEADER
import fr.shikkanime.ktor.tracing.TracingConfig
import fr.shikkanime.ktor.tracing.impl.InMemorySpanStore
import fr.shikkanime.monitoring.impl.InMemoryMonitoringStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class MonitoringPluginTest {

    @Serializable
    data class CreateItemPayload(val name: String)

    @Serializable
    data class EchoResponse(val name: String, val allocatedSize: Int)

    @Suppress("unused")
    @RestController("/v1/items")
    class ItemController : IController {
        @GetMapping("/{id}")
        suspend fun getItem(@PathParam("id") id: Int): ResponseEntity<EchoResponse> {
            val block = withContext(Dispatchers.Default) {
                ByteArray(128 * 1024) { 1 }
            }
            return ResponseEntity.ok(EchoResponse(name = "item-$id", allocatedSize = block.size))
        }

        @PostMapping
        suspend fun createItem(@RequestBody body: CreateItemPayload): ResponseEntity<EchoResponse> =
            ResponseEntity.ok(EchoResponse(name = body.name, allocatedSize = body.name.length))

        @PostMapping("/upload")
        fun uploadText(@RequestBody body: String): ResponseEntity<EchoResponse> =
            ResponseEntity.ok(EchoResponse(name = "uploaded", allocatedSize = body.length))

        @GetMapping("/boom")
        fun fail(): ResponseEntity<EchoResponse> =
            throw IllegalStateException("internal error")
    }

    private fun streamingTextContent(text: String): OutgoingContent.ReadChannelContent =
        object : OutgoingContent.ReadChannelContent() {
            override val contentType: ContentType = ContentType.Text.Plain

            override fun readFrom(): ByteReadChannel =
                ByteReadChannel(text.toByteArray())
        }

    @Nested
    @DisplayName("tests for HTTP request monitoring, sizes, resources, and trace correlation")
    inner class RequestMonitoringTests {

        @Test
        @DisplayName("should record latency, request and response sizes, CPU, allocations, and route template")
        fun `should record latency, request and response sizes, CPU, allocations, and route template`() =
            testApplication {
                // Given
                val store = InMemoryMonitoringStore()
                val spanStore = InMemorySpanStore()
                val incomingTraceId = "4bf92f3577b34da6a3ce929d0e0e4736"
                val incomingSpanId = "00f067aa0ba902b7"

                application {
                    configureDefaultModules(
                        tracing = TracingConfig(service = "api", exporter = spanStore)
                    )
                    configureMonitoring(
                        MonitoringConfig(
                            service = "api",
                            environment = "test",
                            exporter = store,
                            trackCpuAndMemory = true,
                            resourceSampleRate = 1.0
                        )
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController()))
                    }
                }

                // When
                val getResponse = client.get("/v1/items/42") {
                    header(TRACEPARENT_HEADER, "00-$incomingTraceId-$incomingSpanId-01")
                }
                val postResponse = client.post("/v1/items") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("{\"name\":\"shikkanime\"}")
                }
                val boomResponse = client.get("/v1/items/boom")
                val healthResponse = client.get("/health")

                // Then
                assertEquals(HttpStatusCode.OK, getResponse.status)
                assertEquals(HttpStatusCode.OK, postResponse.status)
                assertEquals(HttpStatusCode.InternalServerError, boomResponse.status)
                assertEquals(HttpStatusCode.OK, healthResponse.status)

                val records = store.snapshot()
                assertEquals(3, records.size)

                val getMetric = records[0]
                assertEquals("api", getMetric.service)
                assertEquals("test", getMetric.environment)
                assertEquals("GET", getMetric.method)
                assertEquals("/v1/items/{id}", getMetric.route)
                assertEquals(200, getMetric.statusCode)
                assertTrue(getMetric.durationNanos >= 0L)
                assertTrue(getMetric.responseBytes > 0L)
                assertNotNull(getMetric.cpuTimeNanos)
                assertTrue(getMetric.cpuTimeNanos!! >= 0L)
                assertNotNull(getMetric.allocatedBytes)
                assertTrue(getMetric.allocatedBytes!! >= 128L * 1024L)
                assertEquals(incomingTraceId, getMetric.traceId)
                assertNotNull(getMetric.spanId)

                val postMetric = records[1]
                assertEquals("POST", postMetric.method)
                assertEquals("/v1/items", postMetric.route)
                assertTrue(postMetric.requestBytes > 0L)

                val boomMetric = records[2]
                assertEquals(500, boomMetric.statusCode)
                assertEquals("IllegalStateException", boomMetric.errorType)
            }

        @Test
        @DisplayName("should measure chunked streaming request body without Content-Length")
        fun `should measure chunked streaming request body without Content-Length`() {
            testApplication {
                // Given
                val store = InMemoryMonitoringStore()
                val streamedInput = "streamed-request-payload-0123456789"
                application {
                    configureMonitoring(
                        MonitoringConfig(
                            service = "worker",
                            exporter = store,
                            trackCpuAndMemory = false
                        )
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController()))
                    }
                }

                // When
                client.post("/v1/items/upload") {
                    setBody(streamingTextContent(streamedInput))
                }

                // Then
                val metric = store.snapshot()
                    .single()
                val expectedBytes = streamedInput.toByteArray()
                    .size
                    .toLong()
                assertEquals(expectedBytes, metric.requestBytes)
                assertEquals(null, metric.cpuTimeNanos)
                assertEquals(null, metric.allocatedBytes)
            }
        }

        @Test
        @DisplayName("should skip resource tracking when sampling rate is zero")
        fun `should skip resource tracking when sampling rate is zero`() =
            testApplication {
                // Given
                val store = InMemoryMonitoringStore()
                application {
                    configureDefaultModules()
                    configureMonitoring(
                        MonitoringConfig(
                            service = "site",
                            exporter = store,
                            trackCpuAndMemory = true,
                            resourceSampleRate = 0.0
                        )
                    )
                    routing {
                        ControllerBinder.register(this, listOf(ItemController()))
                    }
                }

                // When
                client.get("/v1/items/1")

                // Then
                val metric = store.snapshot()
                    .single()
                assertEquals(null, metric.cpuTimeNanos)
                assertEquals(null, metric.allocatedBytes)
            }
    }
}

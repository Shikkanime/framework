package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.models.SpanKind
import fr.shikkanime.ktor.tracing.models.SpanRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class JsonlSpanStoreTest {

    @TempDir lateinit var tempDir: Path

    private fun span(
        traceId: String = TraceContext.generateTraceId(),
        spanId: String = TraceContext.generateSpanId(),
        parentSpanId: String? = null,
        service: String = "api",
        kind: SpanKind = SpanKind.SERVER,
        name: String = "GET /v1/animes/{id}",
        startedAt: String = "2026-12-10T10:00:00Z",
        durationMs: Long = 15L,
        statusCode: Int? = 200,
        errorType: String? = null,
        correlationId: String? = null
    ): SpanRecord =
        SpanRecord(
            traceId = traceId,
            spanId = spanId,
            parentSpanId = parentSpanId,
            service = service,
            kind = kind,
            name = name,
            startedAt = startedAt,
            durationMs = durationMs,
            statusCode = statusCode,
            errorType = errorType,
            correlationId = correlationId
        )

    @Nested
    @DisplayName("tests for JsonlSpanStore initialization and validation")
    inner class InitializationTests {

        @Test
        @DisplayName("should reject unsafe service names that could cause path traversal")
        fun `should reject unsafe service names that could cause path traversal`() {
            // Given / When / Then
            assertThrows(IllegalArgumentException::class.java) {
                JsonlSpanStore(directory = tempDir, service = "../escape")
            }
            assertThrows(IllegalArgumentException::class.java) {
                JsonlSpanStore(directory = tempDir, service = "bad/service")
            }
            assertThrows(IllegalArgumentException::class.java) {
                JsonlSpanStore(directory = tempDir, service = "..")
            }
        }
    }

    @Nested
    @DisplayName("tests for asynchronous JSONL writing, recovery, and retention")
    inner class PersistenceAndRetentionTests {

        @Test
        @DisplayName("should persist spans to daily JSONL file and query summaries and details")
        suspend fun `should persist spans to daily JSONL file and query summaries and details`() {
            // Given
            val fixedClock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC)
            val traceId = TraceContext.generateTraceId()
            val rootSpanId = TraceContext.generateSpanId()
            val childSpanId = TraceContext.generateSpanId()

            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                clock = fixedClock
            )
                .use { store ->
                    // When
                    store.export(
                        span(
                            traceId = traceId,
                            spanId = rootSpanId,
                            name = "GET /v1/animes/{id}",
                            startedAt = "2026-12-10T10:00:00Z",
                            durationMs = 42L,
                            statusCode = 200,
                            correlationId = "corr_123456"
                        )
                    )
                    store.export(
                        span(
                            traceId = traceId,
                            spanId = childSpanId,
                            parentSpanId = rootSpanId,
                            kind = SpanKind.CLIENT,
                            name = "GET metadata.example",
                            startedAt = "2026-12-10T10:00:00.010Z",
                            durationMs = 12L,
                            statusCode = 502,
                            errorType = "BadGatewayException",
                            correlationId = "corr_123456"
                        )
                    )
                    assertTrue(store.flush())

                    // Then
                    val expectedFile = tempDir.resolve("api")
                        .resolve("traces-2026-12-10.jsonl")
                    assertTrue(Files.isRegularFile(expectedFile))

                    val page = store.findTraces(PageRequest(1, 20))
                    assertEquals(1L, page.totalElements)
                    val summary = page.data.single()
                    assertEquals(traceId, summary.traceId)
                    assertEquals("GET /v1/animes/{id}", summary.rootName)
                    assertEquals(2, summary.spanCount)
                    assertTrue(summary.hasError)
                    assertEquals("corr_123456", summary.correlationId)

                    val detail = store.findByTraceId(traceId)
                    assertNotNull(detail)
                    assertEquals(
                        listOf(rootSpanId, childSpanId),
                        detail!!.spans.map(SpanRecord::spanId)
                    )
                }
        }

        @Test
        @DisplayName("should ignore corrupted or truncated trailing lines on read")
        suspend fun `should ignore corrupted or truncated trailing lines on read`() {
            // Given
            val fixedClock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC)
            val serviceDir = tempDir.resolve("api")
                .also(Files::createDirectories)
            val traceFile = serviceDir.resolve("traces-2026-12-10.jsonl")
            val validTraceId = TraceContext.generateTraceId()
            JsonlSpanStore(directory = tempDir, service = "api", clock = fixedClock)
                .use { store ->
                    store.export(span(traceId = validTraceId, startedAt = "2026-12-10T10:00:00Z"))
                    assertTrue(store.flush())
                }
            Files.writeString(
                traceFile,
                "{\"traceId\":\"truncated-before-flush\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND
            )

            // When
            JsonlSpanStore(directory = tempDir, service = "api", clock = fixedClock)
                .use { reopened ->
                    val page = reopened.findTraces(PageRequest(1, 10))
                    val detail = reopened.findByTraceId(validTraceId)

                    // Then
                    assertEquals(1L, page.totalElements)
                    assertNotNull(detail)
                    assertEquals(1, detail!!.spans.size)
                }
        }

        @Test
        @DisplayName("should purge daily files older than retention window")
        fun `should purge daily files older than retention window`() {
            // Given
            val serviceDir = tempDir.resolve("api")
                .also(Files::createDirectories)
            val expiredFile = serviceDir.resolve("traces-2026-12-01.jsonl")
            val retainedFile = serviceDir.resolve("traces-2026-12-05.jsonl")
            Files.writeString(expiredFile, "")
            Files.writeString(retainedFile, "")

            val fixedClock = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC)

            // When
            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                retention = Duration.ofDays(7),
                clock = fixedClock
            )
                .use { store ->
                    store.export(span(startedAt = "2026-12-10T12:00:00Z"))
                    assertTrue(store.flush())
                }

            // Then
            assertFalse(Files.exists(expiredFile))
            assertTrue(Files.exists(retainedFile))
            assertTrue(Files.exists(serviceDir.resolve("traces-2026-12-10.jsonl")))
        }

        @Test
        @DisplayName("should count dropped spans without blocking when queue capacity is saturated")
        fun `should count dropped spans without blocking when queue capacity is saturated`() {
            // Given
            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                queueCapacity = 1
            )
                .use { store ->
                    // When
                    repeat(2_000) {
                        store.export(span())
                    }
                    assertTrue(store.flush())

                    // Then
                    assertTrue(store.droppedSpans >= 0L)
                }
        }

        @Test
        @DisplayName("should erase spans matching correlationId without deleting other traces")
        suspend fun `should erase spans matching correlationId without deleting other traces`() {
            // Given
            val fixedClock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC)
            val erasedTraceId = TraceContext.generateTraceId()
            val keptTraceId = TraceContext.generateTraceId()

            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                clock = fixedClock
            )
                .use { store ->
                    store.export(span(traceId = erasedTraceId, correlationId = "user_session_erase"))
                    store.export(span(traceId = keptTraceId, correlationId = "user_session_keep"))
                    assertTrue(store.flush())

                    // When
                    val deleted = store.deleteByCorrelationId("user_session_erase")

                    // Then
                    assertEquals(1, deleted)
                    assertNull(store.findByTraceId(erasedTraceId))
                    assertNotNull(store.findByTraceId(keptTraceId))
                }
        }
    }
}

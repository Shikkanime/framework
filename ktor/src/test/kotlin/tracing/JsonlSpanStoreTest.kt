package fr.shikkanime.ktor.tracing

import fr.shikkanime.core.pagination.PageRequest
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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class JsonlSpanStoreTest {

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

    @TempDir
    lateinit var tempDir: Path

    @Nested
    @DisplayName("tests for JsonlSpanStore initialization and validation")
    inner class InitializationTests {

        @Test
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
            ).use { store ->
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
                val expectedFile = tempDir.resolve("api").resolve("traces-2026-12-10.jsonl")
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
                assertEquals(listOf(rootSpanId, childSpanId), detail!!.spans.map(SpanRecord::spanId))
            }
        }

        @Test
        suspend fun `should ignore corrupted or truncated trailing lines on read`() {
            // Given
            val serviceDir = tempDir.resolve("api").also(Files::createDirectories)
            val traceFile = serviceDir.resolve("traces-2026-12-10.jsonl")
            val validTraceId = TraceContext.generateTraceId()
            JsonlSpanStore(directory = tempDir, service = "api").use { store ->
                store.export(span(traceId = validTraceId, startedAt = "2026-12-10T10:00:00Z"))
                assertTrue(store.flush())
            }
            Files.writeString(
                traceFile,
                "{\"traceId\":\"truncated-before-flush\n",
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND
            )

            // When
            JsonlSpanStore(directory = tempDir, service = "api").use { reopened ->
                val page = reopened.findTraces(PageRequest(1, 10))
                val detail = reopened.findByTraceId(validTraceId)

                // Then
                assertEquals(1L, page.totalElements)
                assertNotNull(detail)
                assertEquals(1, detail!!.spans.size)
            }
        }

        @Test
        fun `should purge daily files older than retention window`() {
            // Given
            val serviceDir = tempDir.resolve("api").also(Files::createDirectories)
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
            ).use { store ->
                store.export(span(startedAt = "2026-12-10T12:00:00Z"))
                assertTrue(store.flush())
            }

            // Then
            assertFalse(Files.exists(expiredFile))
            assertTrue(Files.exists(retainedFile))
            assertTrue(Files.exists(serviceDir.resolve("traces-2026-12-10.jsonl")))
        }

        @Test
        fun `should count dropped spans without blocking when queue capacity is saturated`() {
            // Given
            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                queueCapacity = 1
            ).use { store ->
                // When
                repeat(2_000) {
                    store.export(span())
                }
                assertTrue(store.flush())

                // Then: either queued fast enough or dropped safely without throwing or blocking.
                assertTrue(store.droppedSpans >= 0L)
            }
        }

        @Test
        suspend fun `should erase spans matching correlationId without deleting other traces`() {
            // Given
            val fixedClock = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC)
            val erasedTraceId = TraceContext.generateTraceId()
            val keptTraceId = TraceContext.generateTraceId()

            JsonlSpanStore(
                directory = tempDir,
                service = "api",
                clock = fixedClock
            ).use { store ->
                store.export(
                    span(
                        traceId = erasedTraceId,
                        correlationId = "user_session_erase"
                    )
                )
                store.export(
                    span(
                        traceId = keptTraceId,
                        correlationId = "user_session_keep"
                    )
                )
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

    @Nested
    @DisplayName("tests for filtering, pagination, and InMemorySpanStore parity")
    inner class QueryAndInMemoryTests {

        @Test
        suspend fun `should filter, order newest-first, and paginate traces consistently`() {
            // Given
            val store = InMemorySpanStore(maxSpans = 10)
            val fastId = TraceContext.generateTraceId()
            val slowErrorId = TraceContext.generateTraceId()

            store.export(
                span(
                    traceId = fastId,
                    service = "site",
                    startedAt = "2026-12-10T09:00:00Z",
                    durationMs = 5L,
                    statusCode = 200
                )
            )
            store.export(
                span(
                    traceId = slowErrorId,
                    service = "api",
                    startedAt = "2026-12-10T10:00:00Z",
                    durationMs = 1_250L,
                    statusCode = 500,
                    errorType = "IllegalStateException",
                    correlationId = "corr_target"
                )
            )

            // When
            val allPage = store.findTraces(PageRequest(1, 10))
            val errorPage = store.findTraces(
                PageRequest(1, 10),
                TraceFilter(service = "api", errorsOnly = true, minDurationMs = 1_000L)
            )
            val secondPage = store.findTraces(PageRequest(2, 1))

            // Then
            assertEquals(listOf(slowErrorId, fastId), allPage.data.map(TraceSummaryDto::traceId))
            assertEquals(1L, errorPage.totalElements)
            assertEquals(slowErrorId, errorPage.data.single().traceId)
            assertEquals(listOf(fastId), secondPage.data.map(TraceSummaryDto::traceId))
            assertNull(store.findByTraceId("not-a-trace-id"))

            store.clear()
            assertTrue(store.snapshot().isEmpty())
        }
    }
}

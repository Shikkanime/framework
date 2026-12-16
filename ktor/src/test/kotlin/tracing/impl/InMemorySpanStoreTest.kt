package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.models.SpanKind
import fr.shikkanime.ktor.tracing.models.SpanRecord
import fr.shikkanime.ktor.tracing.models.TraceFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class InMemorySpanStoreTest {

    private fun span(
        traceId: String = TraceContext.generateTraceId(),
        service: String = "api",
        startedAt: String = "2026-12-10T10:00:00Z",
        durationMs: Long = 15L,
        statusCode: Int? = 200,
        errorType: String? = null,
        correlationId: String? = null
    ): SpanRecord =
        SpanRecord(
            traceId = traceId,
            spanId = TraceContext.generateSpanId(),
            service = service,
            kind = SpanKind.SERVER,
            name = "GET /v1/animes/{id}",
            startedAt = startedAt,
            durationMs = durationMs,
            statusCode = statusCode,
            errorType = errorType,
            correlationId = correlationId
        )

    @Nested
    @DisplayName("tests for filtering, pagination, eviction, and erasure")
    inner class StoreBehaviorTests {

        @Test
        @DisplayName("should filter, order newest-first, and paginate traces consistently")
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

            val deleted = store.deleteByCorrelationId("corr_target")
            assertEquals(1, deleted)
            assertNull(store.findByTraceId(slowErrorId))
            assertNotNull(store.findByTraceId(fastId))

            store.clear()
            assertTrue(store.snapshot()
                .isEmpty())
        }

        @Test
        @DisplayName("should evict oldest span in FIFO order when maxSpans is exceeded")
        fun `should evict oldest span in FIFO order when maxSpans is exceeded`() {
            // Given
            val store = InMemorySpanStore(maxSpans = 2)
            val first = span(startedAt = "2026-12-10T08:00:00Z")
            val second = span(startedAt = "2026-12-10T09:00:00Z")
            val third = span(startedAt = "2026-12-10T10:00:00Z")

            // When
            store.export(first)
            store.export(second)
            store.export(third)

            // Then
            assertEquals(listOf(second.traceId, third.traceId), store.snapshot()
                .map(SpanRecord::traceId))
        }
    }
}

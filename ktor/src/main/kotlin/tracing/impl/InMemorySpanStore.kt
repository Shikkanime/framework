package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.SpanExporter
import fr.shikkanime.ktor.tracing.SpanReader
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.models.SpanRecord
import fr.shikkanime.ktor.tracing.models.TraceFilter

/**
 * Thread-safe bounded in-memory [SpanExporter] and [SpanReader] for tests and local diagnostics.
 *
 * When capacity exceeds `maxSpans`, the oldest span is evicted in FIFO order.
 */
class InMemorySpanStore(
    private val maxSpans: Int = DEFAULT_MAX_SPANS
) : SpanExporter, SpanReader {
    companion object {
        private const val DEFAULT_MAX_SPANS = 10_000
    }

    private val lock = Any()
    private val buffer = ArrayDeque<SpanRecord>()

    init {
        require(maxSpans > 0) { "maxSpans must be positive" }
    }

    override suspend fun findTraces(
        pageRequest: PageRequest,
        filter: TraceFilter
    ): Page<TraceSummaryDto> =
        SpanAggregator.aggregateTraces(snapshot(), pageRequest, filter)

    override suspend fun findByTraceId(traceId: String): TraceDetailDto? =
        SpanAggregator.buildTraceDetail(snapshot(), traceId)

    /**
     * Returns an immutable snapshot of all spans currently stored in insertion order.
     *
     * @return list of currently buffered [SpanRecord] items.
     */
    fun snapshot(): List<SpanRecord> =
        synchronized(lock) { buffer.toList() }

    override fun export(span: SpanRecord) {
        synchronized(lock) {
            if (buffer.size >= maxSpans)
                buffer.removeFirst()

            buffer.addLast(span)
        }
    }

    override suspend fun deleteByCorrelationId(correlationId: String): Int {
        if (!TraceContext.isValidCorrelationId(correlationId))
            return 0

        synchronized(lock) {
            val before = buffer.size
            buffer.removeAll { it.correlationId == correlationId }
            return before - buffer.size
        }
    }

    /**
     * Clears all spans from memory.
     *
     * @return nothing; all buffered spans are removed.
     */
    fun clear() {
        synchronized(lock) { buffer.clear() }
    }
}

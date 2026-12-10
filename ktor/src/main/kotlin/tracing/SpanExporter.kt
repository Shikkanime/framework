package fr.shikkanime.ktor.tracing

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import java.time.Instant

/**
 * Non-blocking sink receiving completed [SpanRecord]s from Ktor server and client plugins.
 *
 * Implementations called on request paths must return immediately without blocking on disk or
 * network I/O.
 */
interface SpanExporter : AutoCloseable {
    /**
     * Enqueues or records [span] without blocking the caller thread.
     *
     * @param span completed telemetry span to export.
     */
    fun export(span: SpanRecord)

    /** Releases underlying resources, flushing any buffered spans when applicable. */
    override fun close() {}
}

/**
 * Default no-op [SpanExporter] performing zero I/O while keeping W3C `traceparent` propagation
 * active.
 */
object NoopSpanExporter : SpanExporter {
    override fun export(span: SpanRecord) = Unit
}

/**
 * Asynchronous query and deletion interface over stored telemetry spans.
 */
interface SpanReader {
    /**
     * Returns a paginated list of trace summaries matching [filter], ordered newest-first.
     *
     * @param pageRequest one-based page bounds.
     * @param filter optional criteria narrowing the returned traces.
     * @return a [Page] of [TraceSummaryDto] matching [filter].
     */
    suspend fun findTraces(
        pageRequest: PageRequest,
        filter: TraceFilter = TraceFilter()
    ): Page<TraceSummaryDto>

    /**
     * Loads all recorded spans for [traceId] ordered chronologically, or `null` when absent.
     *
     * @param traceId W3C trace identifier to inspect.
     * @return the [TraceDetailDto], or `null` if [traceId] is invalid or unknown.
     */
    suspend fun findByTraceId(traceId: String): TraceDetailDto?

    /**
     * Deletes every stored span matching [correlationId] to support GDPR erasure requests.
     *
     * @param correlationId validated correlation token whose spans must be removed.
     * @return number of deleted spans.
     */
    suspend fun deleteByCorrelationId(correlationId: String): Int = 0
}

/**
 * Thread-safe bounded in-memory [SpanExporter] and [SpanReader], ideal for tests and diagnostics.
 *
 * When capacity [maxSpans] is exceeded, the oldest span is evicted in FIFO order.
 *
 * @property maxSpans maximum number of spans retained in memory.
 */
class InMemorySpanStore(
    private val maxSpans: Int = DEFAULT_MAX_SPANS
) : SpanExporter, SpanReader {
    private val lock = Any()
    private val buffer = ArrayDeque<SpanRecord>()

    init {
        require(maxSpans > 0) { "maxSpans must be positive" }
    }

    override fun export(span: SpanRecord) {
        synchronized(lock) {
            if (buffer.size >= maxSpans)
                buffer.removeFirst()

            buffer.addLast(span)
        }
    }

    /**
     * Returns an immutable snapshot of all spans currently stored in insertion order.
     *
     * @return list of currently buffered [SpanRecord]s.
     */
    fun snapshot(): List<SpanRecord> =
        synchronized(lock) { buffer.toList() }

    /** Clears all spans from memory. */
    fun clear() {
        synchronized(lock) { buffer.clear() }
    }

    override suspend fun findTraces(
        pageRequest: PageRequest,
        filter: TraceFilter
    ): Page<TraceSummaryDto> =
        aggregateTraces(snapshot(), pageRequest, filter)

    override suspend fun findByTraceId(traceId: String): TraceDetailDto? =
        buildTraceDetail(snapshot(), traceId)

    override suspend fun deleteByCorrelationId(correlationId: String): Int {
        if (!TraceContext.isValidCorrelationId(correlationId))
            return 0

        synchronized(lock) {
            val before = buffer.size
            buffer.removeAll { it.correlationId == correlationId }
            return before - buffer.size
        }
    }

    companion object {
        private const val DEFAULT_MAX_SPANS = 10_000
    }
}

/**
 * Groups raw spans by trace identifier, applies [filter], sorts newest-first, and slices [pageRequest].
 */
internal fun aggregateTraces(
    spans: List<SpanRecord>,
    pageRequest: PageRequest,
    filter: TraceFilter
): Page<TraceSummaryDto> {
    val matching = spans.groupBy(SpanRecord::traceId)
        .values
        .mapNotNull { traceSpans -> summarizeTrace(traceSpans, filter) }
        .sortedByDescending { parseInstantOrEpoch(it.startedAt) }

    val total = matching.size.toLong()
    val fromIndex = pageRequest.offset.coerceAtMost(total).toInt()
    val toIndex = (pageRequest.offset + pageRequest.size).coerceAtMost(total).toInt()

    return Page(
        data = matching.subList(fromIndex, toIndex),
        page = pageRequest.page,
        size = pageRequest.size,
        totalElements = total
    )
}

/**
 * Filters [spans] for [traceId] and builds a chronologically ordered [TraceDetailDto].
 */
internal fun buildTraceDetail(spans: List<SpanRecord>, traceId: String): TraceDetailDto? {
    if (!TraceContext.isValidTraceId(traceId))
        return null

    val matching = spans.filter { it.traceId == traceId }
        .sortedBy { parseInstantOrEpoch(it.startedAt) }

    return if (matching.isEmpty()) null else TraceDetailDto(traceId, matching)
}

private fun summarizeTrace(spans: List<SpanRecord>, filter: TraceFilter): TraceSummaryDto? {
    val ordered = spans.sortedBy { parseInstantOrEpoch(it.startedAt) }
    val root = ordered.firstOrNull { it.parentSpanId == null } ?: ordered.first()
    val hasError = ordered.any { it.errorType != null || (it.statusCode != null && it.statusCode >= 500) }
    val durationMs = ordered.firstOrNull { it.parentSpanId == null }?.durationMs
        ?: ordered.maxOf(SpanRecord::durationMs)
    val correlationId = ordered.firstNotNullOfOrNull(SpanRecord::correlationId)
    val startedInstant = parseInstantOrEpoch(root.startedAt)

    if (filter.service != null && ordered.none { it.service == filter.service })
        return null
    if (filter.errorsOnly && !hasError)
        return null
    if (filter.correlationId != null && ordered.none { it.correlationId == filter.correlationId })
        return null
    if (filter.minDurationMs != null && durationMs < filter.minDurationMs)
        return null
    if (filter.from != null && startedInstant.isBefore(filter.from))
        return null
    if (filter.to != null && startedInstant.isAfter(filter.to))
        return null

    return TraceSummaryDto(
        traceId = root.traceId,
        rootName = root.name,
        service = root.service,
        startedAt = root.startedAt,
        durationMs = durationMs,
        statusCode = root.statusCode,
        hasError = hasError,
        spanCount = ordered.size,
        correlationId = correlationId
    )
}

private fun parseInstantOrEpoch(value: String): Instant =
    runCatching { Instant.parse(value) }.getOrDefault(Instant.EPOCH)

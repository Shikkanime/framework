package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.models.SpanRecord
import fr.shikkanime.ktor.tracing.models.TraceFilter
import java.time.Instant

private const val HTTP_SERVER_ERROR_THRESHOLD = 500

/**
 * Shared aggregation, filtering, and pagination helpers for [SpanRecord] collections.
 */
internal object SpanAggregator {
    /**
     * Parses an ISO-8601 timestamp, falling back to [Instant.EPOCH] when unparseable.
     *
     * @param value candidate ISO-8601 timestamp string.
     * @return the parsed [Instant], or [Instant.EPOCH].
     */
    private fun parseInstantOrEpoch(value: String): Instant =
        runCatching { Instant.parse(value) }
            .getOrDefault(Instant.EPOCH)

    /**
     * Checks whether [span] recorded an exception type or an HTTP 5xx status code.
     *
     * @param span telemetry span under inspection.
     * @return `true` when [span] represents an error.
     */
    private fun isErrorSpan(span: SpanRecord): Boolean =
        span.errorType != null ||
            (span.statusCode != null && span.statusCode >= HTTP_SERVER_ERROR_THRESHOLD)

    /**
     * Evaluates whether a trace matches [filter].
     *
     * @param ordered spans of one trace ordered chronologically.
     * @param filter active query criteria.
     * @param hasError whether any span in the trace carries an error.
     * @param durationMs computed duration of the trace in milliseconds.
     * @param startedInstant parsed start instant of the representative span.
     * @return `true` when the trace satisfies every active criterion in [filter].
     */
    private fun matchesFilter(
        ordered: List<SpanRecord>,
        filter: TraceFilter,
        hasError: Boolean,
        durationMs: Long,
        startedInstant: Instant
    ): Boolean {
        if (filter.service != null && ordered.none { it.service == filter.service })
            return false
        if (filter.errorsOnly && !hasError)
            return false
        if (filter.correlationId != null && ordered.none { it.correlationId == filter.correlationId })
            return false
        if (filter.minDurationMs != null && durationMs < filter.minDurationMs)
            return false
        if (filter.from != null && startedInstant.isBefore(filter.from))
            return false
        if (filter.to != null && startedInstant.isAfter(filter.to))
            return false

        return true
    }

    /**
     * Builds a [TraceSummaryDto] from all spans sharing one trace identifier if [filter] matches.
     *
     * @param spans spans belonging to the same `traceId`.
     * @param filter active filter criteria.
     * @return the aggregated [TraceSummaryDto], or `null` when excluded by [filter].
     */
    private fun summarizeTrace(spans: List<SpanRecord>, filter: TraceFilter): TraceSummaryDto? {
        val ordered = spans.sortedBy { parseInstantOrEpoch(it.startedAt) }
        val root = ordered.firstOrNull { it.parentSpanId == null } ?: ordered.first()
        val hasError = ordered.any(::isErrorSpan)
        val durationMs = ordered.firstOrNull { it.parentSpanId == null }?.durationMs
            ?: ordered.maxOf(SpanRecord::durationMs)
        val correlationId = ordered.firstNotNullOfOrNull(SpanRecord::correlationId)
        val startedInstant = parseInstantOrEpoch(root.startedAt)

        if (!matchesFilter(ordered, filter, hasError, durationMs, startedInstant))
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

    /**
     * Groups [spans] by trace identifier, applies [filter], sorts newest-first, and slices
     * [pageRequest].
     *
     * @param spans raw spans read from the underlying store.
     * @param pageRequest one-based pagination bounds.
     * @param filter criteria narrowing the returned traces.
     * @return a [Page] of matching [TraceSummaryDto] items.
     */
    fun aggregateTraces(
        spans: List<SpanRecord>,
        pageRequest: PageRequest,
        filter: TraceFilter
    ): Page<TraceSummaryDto> {
        if (spans.isEmpty())
            return Page(emptyList(), pageRequest.page, pageRequest.size, 0L)

        val matching = spans.groupBy(SpanRecord::traceId)
            .values
            .mapNotNull { traceSpans -> summarizeTrace(traceSpans, filter) }
            .sortedByDescending { parseInstantOrEpoch(it.startedAt) }

        val total = matching.size.toLong()
        val fromIndex = pageRequest.offset
            .coerceAtMost(total)
            .toInt()
        val toIndex = (pageRequest.offset + pageRequest.size)
            .coerceAtMost(total)
            .toInt()

        return Page(
            data = matching.subList(fromIndex, toIndex),
            page = pageRequest.page,
            size = pageRequest.size,
            totalElements = total
        )
    }

    /**
     * Filters [spans] for [traceId] and constructs a chronologically ordered [TraceDetailDto].
     *
     * @param spans raw spans read from the underlying store.
     * @param traceId target W3C trace identifier.
     * @return the [TraceDetailDto], or `null` when [traceId] is invalid or absent.
     */
    fun buildTraceDetail(spans: List<SpanRecord>, traceId: String): TraceDetailDto? {
        if (!TraceContext.isValidTraceId(traceId))
            return null

        val matching = spans.filter { it.traceId == traceId }
            .sortedBy { parseInstantOrEpoch(it.startedAt) }

        if (matching.isEmpty())
            return null

        return TraceDetailDto(traceId, matching)
    }
}

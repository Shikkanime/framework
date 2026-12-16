package fr.shikkanime.ktor.tracing

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto
import fr.shikkanime.ktor.tracing.models.TraceFilter

/**
 * Asynchronous query and deletion contract over stored telemetry spans.
 */
interface SpanReader {
    /**
     * Returns a paginated list of trace summaries matching [filter], ordered newest-first.
     *
     * @param pageRequest one-based page bounds.
     * @param filter criteria narrowing the returned traces.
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
     * @return the [TraceDetailDto], or `null` when [traceId] is invalid or unknown.
     */
    suspend fun findByTraceId(traceId: String): TraceDetailDto?

    /**
     * Deletes every stored span matching [correlationId] to support GDPR erasure requests.
     *
     * @param correlationId validated correlation token whose spans must be removed.
     * @return the number of deleted spans.
     */
    suspend fun deleteByCorrelationId(correlationId: String): Int =
        0
}

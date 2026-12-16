package fr.shikkanime.ktor.tracing

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Classifies the role of a recorded [SpanRecord] within a distributed trace.
 */
@Serializable
enum class SpanKind {
    /** Incoming HTTP request handled by a Ktor server application. */
    SERVER,

    /** Outgoing HTTP request sent through a traced Ktor HTTP client. */
    CLIENT,

    /** Application-defined in-process span recorded via [withSpan]. */
    INTERNAL
}

/**
 * Privacy-minimized telemetry record for a single operation span.
 *
 * Records structural timing, status, matched route template, and exception class name without
 * persisting request bodies, query strings, IP addresses, or raw exception messages.
 *
 * @property traceId 32-char lowercase hex W3C trace identifier.
 * @property spanId 16-char lowercase hex W3C span identifier.
 * @property parentSpanId upstream parent span identifier, or `null` for a root span.
 * @property service logical name of the emitting service.
 * @property kind span role ([SpanKind.SERVER], [SpanKind.CLIENT], or [SpanKind.INTERNAL]).
 * @property name low-cardinality span name (e.g. `GET /v1/animes/{id}` or `GET api.example.com`).
 * @property startedAt UTC ISO-8601 instant when the span started.
 * @property durationMs elapsed duration in milliseconds.
 * @property statusCode HTTP response status code when applicable, or `null`.
 * @property responseBytes response payload size in bytes when known, or `null`.
 * @property errorType sanitized exception simple class name or error marker, never a raw message.
 * @property correlationId strictly optional caller-supplied correlation identifier.
 * @property attributes bounded non-PII diagnostic attributes attached to the span.
 */
@Serializable
data class SpanRecord(
    val traceId: String,
    val spanId: String,
    val parentSpanId: String? = null,
    val service: String,
    val kind: SpanKind,
    val name: String,
    val startedAt: String,
    val durationMs: Long,
    val statusCode: Int? = null,
    val responseBytes: Long? = null,
    val errorType: String? = null,
    val correlationId: String? = null,
    val attributes: Map<String, String> = emptyMap()
)

/**
 * Aggregated trace summary returned by paginated trace listing endpoints.
 *
 * @property traceId 32-char lowercase hex W3C trace identifier.
 * @property rootName name of the earliest root or earliest recorded span in the trace.
 * @property service service name of the representative span.
 * @property startedAt UTC ISO-8601 instant of the earliest span in the trace.
 * @property durationMs maximum span duration or root span duration in milliseconds.
 * @property statusCode status code of the representative span, or `null`.
 * @property hasError `true` when any span in the trace recorded an error or HTTP 5xx status.
 * @property spanCount total number of recorded spans belonging to this trace.
 * @property correlationId optional correlation identifier if attached to any span in the trace.
 */
@Serializable
data class TraceSummaryDto(
    val traceId: String,
    val rootName: String,
    val service: String,
    val startedAt: String,
    val durationMs: Long,
    val statusCode: Int? = null,
    val hasError: Boolean,
    val spanCount: Int,
    val correlationId: String? = null
)

/**
 * Full span timeline for a single distributed trace.
 *
 * @property traceId 32-char lowercase hex W3C trace identifier.
 * @property spans recorded spans sharing [traceId], ordered chronologically by start time.
 */
@Serializable
data class TraceDetailDto(
    val traceId: String,
    val spans: List<SpanRecord>
)

/**
 * Filter criteria applied when querying traces from a [SpanReader].
 *
 * @property service exact service name to match, or `null` for any service.
 * @property errorsOnly when `true`, retains only traces with at least one error or 5xx span.
 * @property correlationId exact optional correlation identifier to match, or `null`.
 * @property minDurationMs minimum trace duration in milliseconds, or `null`.
 * @property from inclusive lower bound on trace start time, or `null`.
 * @property to inclusive upper bound on trace start time, or `null`.
 */
data class TraceFilter(
    val service: String? = null,
    val errorsOnly: Boolean = false,
    val correlationId: String? = null,
    val minDurationMs: Long? = null,
    val from: Instant? = null,
    val to: Instant? = null
)

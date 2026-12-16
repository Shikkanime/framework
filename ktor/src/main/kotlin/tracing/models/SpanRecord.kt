package fr.shikkanime.ktor.tracing.models

import kotlinx.serialization.Serializable

/**
 * Privacy-minimized telemetry record for a single operation span.
 *
 * Records structural timing, status, matched route template, and exception class name without
 * persisting request bodies, query strings, IP addresses, or raw exception messages.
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

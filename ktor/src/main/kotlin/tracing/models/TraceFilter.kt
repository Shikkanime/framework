package fr.shikkanime.ktor.tracing.models

import fr.shikkanime.ktor.tracing.SpanReader
import java.time.Instant

/**
 * Filter criteria applied when querying traces from a [SpanReader].
 */
data class TraceFilter(
    val service: String? = null,
    val errorsOnly: Boolean = false,
    val correlationId: String? = null,
    val minDurationMs: Long? = null,
    val from: Instant? = null,
    val to: Instant? = null
)

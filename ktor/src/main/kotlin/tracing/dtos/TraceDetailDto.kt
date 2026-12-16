package fr.shikkanime.ktor.tracing.dtos

import fr.shikkanime.ktor.tracing.models.SpanRecord
import kotlinx.serialization.Serializable

/**
 * Full span timeline for a single distributed trace ordered chronologically by start time.
 */
@Serializable
data class TraceDetailDto(
    val traceId: String,
    val spans: List<SpanRecord>
)

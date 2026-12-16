package fr.shikkanime.ktor.tracing.dtos

import kotlinx.serialization.Serializable

/**
 * Aggregated trace summary returned by paginated trace listing endpoints.
 */
@Serializable
data class TraceSummaryDto(
    val traceId: String,
    val rootName: String,
    val service: String,
    val startedAt: String,
    val durationMs: Long,
    val statusCode: Int?,
    val hasError: Boolean,
    val spanCount: Int,
    val correlationId: String?
)

package fr.shikkanime.ktor.tracing.dtos

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.models.TraceFilter
import fr.shikkanime.validator.Max
import fr.shikkanime.validator.Min

/**
 * Query parameters accepted by the trace listing endpoint, bound and validated by the framework.
 */
data class TraceQuery(
    @Min(PageRequest.MIN_PAGE) val page: Int = PageRequest.DEFAULT_PAGE,
    @Min(PageRequest.MIN_SIZE)
    @Max(PageRequest.MAX_SIZE)
    val size: Int = PageRequest.DEFAULT_SIZE,
    val service: String?,
    val errorsOnly: Boolean = false,
    val correlationId: String?,
    @Min(0) val minDurationMs: Long?
) {
    /**
     * Converts pagination bounds to [PageRequest].
     *
     * @return the validated [PageRequest].
     */
    fun toPageRequest(): PageRequest =
        PageRequest(page, size)

    /**
     * Converts filter fields to [TraceFilter].
     *
     * @return the [TraceFilter] populated from this query.
     */
    fun toFilter(): TraceFilter =
        TraceFilter(
            service = service?.takeIf(String::isNotBlank),
            errorsOnly = errorsOnly,
            correlationId = correlationId?.takeIf(String::isNotBlank),
            minDurationMs = minDurationMs
        )
}

package fr.shikkanime.monitoring.dtos

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.monitoring.models.MonitoringFilter
import fr.shikkanime.validator.Max
import fr.shikkanime.validator.Min

/**
 * Validated query parameters accepted by the request metrics listing endpoint.
 */
data class MonitoringQuery(
    @Min(PageRequest.MIN_PAGE) val page: Int = PageRequest.DEFAULT_PAGE,
    @Min(PageRequest.MIN_SIZE)
    @Max(PageRequest.MAX_SIZE)
    val size: Int = PageRequest.DEFAULT_SIZE,
    val service: String?,
    val method: String?,
    val route: String?,
    val minStatusCode: Int?,
    val maxStatusCode: Int?,
    @Min(0) val minDurationMs: Long?,
    @Min(0) val minDbQueries: Int?,
    val onlyErrors: Boolean = false,
    val onlySlow: Boolean = false,
    val onlyNPlusOne: Boolean = false,
    val traceId: String?
) {
    /**
     * Converts pagination bounds into a framework [PageRequest].
     *
     * @return validated [PageRequest].
     */
    fun toPageRequest(): PageRequest =
        PageRequest(page, size)

    /**
     * Converts non-blank query parameters into a [MonitoringFilter].
     *
     * @return populated [MonitoringFilter].
     */
    fun toFilter(): MonitoringFilter =
        MonitoringFilter(
            service = service?.takeIf(String::isNotBlank),
            method = method?.takeIf(String::isNotBlank)
                ?.uppercase(),
            route = route?.takeIf(String::isNotBlank),
            minStatusCode = minStatusCode,
            maxStatusCode = maxStatusCode,
            minDurationMs = minDurationMs,
            minDbQueries = minDbQueries,
            onlyErrors = onlyErrors,
            onlySlow = onlySlow,
            onlyNPlusOne = onlyNPlusOne,
            traceId = traceId?.takeIf(String::isNotBlank)
        )
}

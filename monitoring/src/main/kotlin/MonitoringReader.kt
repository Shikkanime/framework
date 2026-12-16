package fr.shikkanime.monitoring

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.monitoring.dtos.MonitoringOverviewDto
import fr.shikkanime.monitoring.dtos.RouteStatsDto
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringFilter
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot

/**
 * Asynchronous query contract backing the opt-in JSON monitoring endpoints and dashboards.
 */
interface MonitoringReader {
    /**
     * Computes aggregated overview statistics and current system health, optionally filtered by [service].
     *
     * @param service optional service name filter, or `null` for all recorded services.
     * @return aggregated [MonitoringOverviewDto].
     */
    suspend fun getOverview(service: String? = null): MonitoringOverviewDto

    /**
     * Computes per-route latency, payload size, CPU, memory allocation, and database stats.
     *
     * @param service optional service name filter, or `null` for all recorded services.
     * @return list of [RouteStatsDto] sorted by request volume and latency.
     */
    suspend fun getRouteStats(service: String? = null): List<RouteStatsDto>

    /**
     * Returns a paginated list of individual request metrics matching [filter], ordered newest-first.
     *
     * @param pageRequest one-based pagination bounds.
     * @param filter filter criteria narrowing returned records.
     * @return [Page] of matching [HttpRequestMetric] entries.
     */
    suspend fun findRequests(
        pageRequest: PageRequest,
        filter: MonitoringFilter = MonitoringFilter()
    ): Page<HttpRequestMetric>

    /**
     * Returns the latest recorded [SystemMetricsSnapshot], or collects a fresh live snapshot.
     *
     * @return latest or freshly collected [SystemMetricsSnapshot].
     */
    suspend fun getSystemSnapshot(): SystemMetricsSnapshot
}

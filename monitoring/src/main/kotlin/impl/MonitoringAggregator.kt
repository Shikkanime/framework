package fr.shikkanime.monitoring.impl

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.monitoring.dtos.MonitoringOverviewDto
import fr.shikkanime.monitoring.dtos.RouteStatsDto
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringFilter
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import java.time.Instant
import kotlin.math.ceil

private const val HTTP_SERVER_ERROR_THRESHOLD = 500
private const val NANOS_PER_MILLI = 1_000_000.0
private const val PERCENTILE_50 = 0.50
private const val PERCENTILE_95 = 0.95
private const val PERCENTILE_99 = 0.99
private const val TOP_SLOW_ROUTES_LIMIT = 10

/**
 * Pure filtering, percentile, and summary aggregation helpers over [HttpRequestMetric] collections.
 */
internal object MonitoringAggregator {
    /**
     * Parses an ISO-8601 timestamp string, falling back to [Instant.EPOCH] when unparseable.
     *
     * @param value ISO-8601 timestamp string.
     * @return parsed [Instant], or [Instant.EPOCH].
     */
    private fun parseInstantOrEpoch(value: String): Instant =
        runCatching { Instant.parse(value) }
            .getOrDefault(Instant.EPOCH)

    /**
     * Checks whether [metric] represents an HTTP 5xx response or recorded an unhandled/controller error.
     *
     * @param metric recorded request metric.
     * @return `true` when [metric] represents an error.
     */
    private fun isErrorMetric(metric: HttpRequestMetric): Boolean =
        metric.errorType != null ||
            (metric.statusCode != null && metric.statusCode >= HTTP_SERVER_ERROR_THRESHOLD)

    /**
     * Evaluates whether [metric] satisfies every active criterion in [filter].
     *
     * @param metric recorded request metric.
     * @param filter active query criteria.
     * @return `true` when [metric] matches all filters.
     */
    private fun matchesIdentityAndRoute(
        metric: HttpRequestMetric,
        filter: MonitoringFilter
    ): Boolean =
        (filter.service == null || metric.service == filter.service) &&
            (filter.method == null || metric.method.equals(filter.method, ignoreCase = true)) &&
            (filter.route == null || metric.route == filter.route) &&
            (filter.traceId == null || metric.traceId == filter.traceId)

    /**
     * Evaluates status, latency, and database threshold criteria in [filter].
     *
     * @param metric recorded request metric.
     * @param filter active query criteria.
     * @return `true` when numeric and boolean filters match.
     */
    private fun matchesThresholds(metric: HttpRequestMetric, filter: MonitoringFilter): Boolean {
        val status = metric.statusCode
        val statusOk = (filter.minStatusCode == null || (status != null && status >= filter.minStatusCode)) &&
            (filter.maxStatusCode == null || (status != null && status <= filter.maxStatusCode))
        val durationOk = filter.minDurationMs == null || metric.durationMs >= filter.minDurationMs
        val dbOk = filter.minDbQueries == null || metric.dbQueryCount >= filter.minDbQueries
        val flagsOk = (!filter.onlyErrors || isErrorMetric(metric)) &&
            (!filter.onlySlow || metric.slow) &&
            (!filter.onlyNPlusOne || metric.nPlusOneSuspected)
        return statusOk &&
            durationOk &&
            dbOk &&
            flagsOk
    }

    /**
     * Computes a nearest-rank [percentile] (`0.0..1.0`) from pre-sorted values.
     *
     * @param sortedValues values sorted in ascending order.
     * @param percentile target quantile fraction in `0.0..1.0`.
     * @return percentile value, or `0L` when empty.
     */
    fun percentile(sortedValues: List<Long>, percentile: Double): Long {
        if (sortedValues.isEmpty())
            return 0L
        val rank = ceil(percentile * sortedValues.size)
            .toInt()
            .coerceIn(1, sortedValues.size)
        return sortedValues[rank - 1]
    }

    /**
     * Builds per-route aggregated statistics for records matching optional [service].
     *
     * @param metrics raw request metrics snapshot.
     * @param service optional service name filter.
     * @return list of [RouteStatsDto] sorted by descending `p95DurationMs` then `requestCount`.
     */
    fun buildRouteStats(
        metrics: List<HttpRequestMetric>,
        service: String? = null
    ): List<RouteStatsDto> {
        val filtered = if (service.isNullOrBlank())
            metrics
        else
            metrics.filter { it.service == service }

        return filtered.groupBy { it.method to it.route }
            .map { (key, group) -> summarizeRoute(key.first, key.second, group) }
            .sortedWith(
                compareByDescending(RouteStatsDto::p95DurationMs)
                    .thenByDescending(RouteStatsDto::requestCount)
            )
    }

    /**
     * Summarizes a non-empty list of metrics sharing `(method, route)` into a [RouteStatsDto].
     *
     * @param method HTTP method.
     * @param route low-cardinality route template.
     * @param group metrics sharing this method and route.
     * @return aggregated [RouteStatsDto].
     */
    private fun summarizeRoute(
        method: String,
        route: String,
        group: List<HttpRequestMetric>
    ): RouteStatsDto {
        val count = group.size.toLong()
        val sortedDurations = group.map(HttpRequestMetric::durationMs)
            .sorted()
        val errors = group.count(::isErrorMetric)
            .toLong()
        val cpuValues = group.mapNotNull(HttpRequestMetric::cpuTimeNanos)
        val allocValues = group.mapNotNull(HttpRequestMetric::allocatedBytes)

        return RouteStatsDto(
            method = method,
            route = route,
            requestCount = count,
            errorCount = errors,
            errorRate = errors.toDouble() / count.toDouble(),
            avgDurationMs = sortedDurations.average(),
            p50DurationMs = percentile(sortedDurations, PERCENTILE_50),
            p95DurationMs = percentile(sortedDurations, PERCENTILE_95),
            p99DurationMs = percentile(sortedDurations, PERCENTILE_99),
            maxDurationMs = sortedDurations.last(),
            avgRequestBytes = group.sumOf(HttpRequestMetric::requestBytes) / count,
            avgResponseBytes = group.sumOf(HttpRequestMetric::responseBytes) / count,
            avgCpuTimeMs = cpuValues.takeIf(List<Long>::isNotEmpty)
                ?.let { values -> values.average() / NANOS_PER_MILLI },
            avgAllocatedBytes = allocValues.takeIf(List<Long>::isNotEmpty)
                ?.let { values -> values.sum() / values.size.toLong() },
            avgDbQueries = group.sumOf(HttpRequestMetric::dbQueryCount)
                .toDouble() / count.toDouble(),
            maxDbQueries = group.maxOf(HttpRequestMetric::dbQueryCount),
            nPlusOneCount = group.count(HttpRequestMetric::nPlusOneSuspected)
                .toLong()
        )
    }

    /**
     * Builds a [MonitoringOverviewDto] from recorded [metrics] and current [system] snapshot.
     *
     * @param metrics raw request metrics snapshot.
     * @param system live or latest [SystemMetricsSnapshot].
     * @param service optional service filter overriding the system default service label when set.
     * @return aggregated [MonitoringOverviewDto].
     */
    fun buildOverview(
        metrics: List<HttpRequestMetric>,
        system: SystemMetricsSnapshot,
        service: String? = null
    ): MonitoringOverviewDto {
        val scoped = if (service.isNullOrBlank())
            metrics
        else
            metrics.filter { it.service == service }
        val sortedDurations = scoped.map(HttpRequestMetric::durationMs)
            .sorted()
        val totalCount = scoped.size.toLong()
        val errors = scoped.count(::isErrorMetric)
            .toLong()

        return MonitoringOverviewDto(
            service = service?.takeIf(String::isNotBlank) ?: system.service,
            environment = system.environment,
            totalRequests = totalCount,
            errorCount = errors,
            errorRate = if (totalCount == 0L)
                0.0
            else
                errors.toDouble() / totalCount.toDouble(),
            slowRequestCount = scoped.count(HttpRequestMetric::slow)
                .toLong(),
            nPlusOneCount = scoped.count(HttpRequestMetric::nPlusOneSuspected)
                .toLong(),
            avgDurationMs = if (sortedDurations.isEmpty())
                0.0
            else
                sortedDurations.average(),
            p50DurationMs = percentile(sortedDurations, PERCENTILE_50),
            p95DurationMs = percentile(sortedDurations, PERCENTILE_95),
            p99DurationMs = percentile(sortedDurations, PERCENTILE_99),
            totalRequestBytes = scoped.sumOf(HttpRequestMetric::requestBytes),
            totalResponseBytes = scoped.sumOf(HttpRequestMetric::responseBytes),
            totalDbQueries = scoped.sumOf { metric -> metric.dbQueryCount.toLong() },
            topSlowRoutes = buildRouteStats(scoped)
                .take(TOP_SLOW_ROUTES_LIMIT),
            system = system
        )
    }

    /**
     * Filters [metrics] according to [filter], orders newest-first, and slices [pageRequest].
     *
     * @param metrics raw request metrics snapshot.
     * @param pageRequest one-based pagination bounds.
     * @param filter filter criteria narrowing returned records.
     * @return paginated [Page] of matching [HttpRequestMetric] entries.
     */
    fun paginateRequests(
        metrics: List<HttpRequestMetric>,
        pageRequest: PageRequest,
        filter: MonitoringFilter
    ): Page<HttpRequestMetric> {
        if (metrics.isEmpty())
            return Page(emptyList(), pageRequest.page, pageRequest.size, 0L)

        val matching = metrics.filter { metric ->
            matchesIdentityAndRoute(metric, filter) && matchesThresholds(metric, filter)
        }
            .sortedByDescending { parseInstantOrEpoch(it.timestamp) }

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
}

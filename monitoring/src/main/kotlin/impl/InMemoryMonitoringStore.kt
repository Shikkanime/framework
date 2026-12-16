package fr.shikkanime.monitoring.impl

import fr.shikkanime.core.pagination.Page
import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.tracing.resolveDefaultService
import fr.shikkanime.monitoring.MonitoringExporter
import fr.shikkanime.monitoring.MonitoringReader
import fr.shikkanime.monitoring.dtos.MonitoringOverviewDto
import fr.shikkanime.monitoring.dtos.RouteStatsDto
import fr.shikkanime.monitoring.internal.JvmResourceMonitor
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringFilter
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import fr.shikkanime.monitoring.resolveDefaultEnvironment
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe bounded in-memory [MonitoringExporter] and [MonitoringReader] retaining recent
 * request metrics in FIFO order and computing live aggregations for pull endpoints and tests.
 */
class InMemoryMonitoringStore(
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
    private val snapshotProvider: () -> SystemMetricsSnapshot = {
        JvmResourceMonitor.collectSystemSnapshot(
            service = resolveDefaultService(),
            environment = resolveDefaultEnvironment(),
            inFlightRequests = 0
        )
    }
) : MonitoringExporter, MonitoringReader {
    companion object {
        private const val DEFAULT_MAX_RECORDS = 10_000
    }

    private val lock = Any()
    private val buffer = ArrayDeque<HttpRequestMetric>()
    private val latestSnapshot = AtomicReference<SystemMetricsSnapshot?>(null)

    init {
        require(maxRecords > 0) { "maxRecords must be positive" }
    }

    override fun exportRequest(metric: HttpRequestMetric) {
        synchronized(lock) {
            if (buffer.size >= maxRecords)
                buffer.removeFirst()

            buffer.addLast(metric)
        }
    }

    override fun exportSystemSnapshot(snapshot: SystemMetricsSnapshot) {
        latestSnapshot.set(snapshot)
    }

    /**
     * Returns an immutable copy of all currently buffered [HttpRequestMetric] items in insertion
     * order.
     *
     * @return immutable list of recorded request metrics.
     */
    fun snapshot(): List<HttpRequestMetric> =
        synchronized(lock) { buffer.toList() }

    /**
     * Removes all buffered request metrics and clears any cached system snapshot.
     */
    fun clear() {
        synchronized(lock) { buffer.clear() }
        latestSnapshot.set(null)
    }

    override suspend fun getOverview(service: String?): MonitoringOverviewDto =
        MonitoringAggregator.buildOverview(
            metrics = snapshot(),
            system = getSystemSnapshot(),
            service = service
        )

    override suspend fun getRouteStats(service: String?): List<RouteStatsDto> =
        MonitoringAggregator.buildRouteStats(snapshot(), service)

    override suspend fun findRequests(
        pageRequest: PageRequest,
        filter: MonitoringFilter
    ): Page<HttpRequestMetric> =
        MonitoringAggregator.paginateRequests(snapshot(), pageRequest, filter)

    override suspend fun getSystemSnapshot(): SystemMetricsSnapshot =
        latestSnapshot.get() ?: snapshotProvider()
}

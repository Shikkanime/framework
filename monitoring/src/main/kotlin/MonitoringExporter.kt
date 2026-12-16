package fr.shikkanime.monitoring

import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot

/**
 * Non-blocking sink receiving completed HTTP request metrics and periodic system snapshots.
 */
interface MonitoringExporter : AutoCloseable {
    /**
     * Records a completed [HttpRequestMetric] without blocking the HTTP request thread.
     *
     * @param metric completed HTTP request telemetry record.
     */
    fun exportRequest(metric: HttpRequestMetric)

    /**
     * Records an infrastructure [SystemMetricsSnapshot], defaulting to no-op for request-only sinks.
     *
     * @param snapshot point-in-time JVM and infrastructure snapshot.
     */
    fun exportSystemSnapshot(snapshot: SystemMetricsSnapshot) {}

    /**
     * Flushes any buffered telemetry and releases underlying resources.
     */
    override fun close() {}
}

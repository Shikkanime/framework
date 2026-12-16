package fr.shikkanime.monitoring.impl

import fr.shikkanime.monitoring.MonitoringExporter
import fr.shikkanime.monitoring.models.HttpRequestMetric

/**
 * Default no-op [MonitoringExporter] performing zero I/O while keeping in-process request
 * telemetry collection active.
 */
object NoopMonitoringExporter : MonitoringExporter {
    override fun exportRequest(metric: HttpRequestMetric) {
        // Intentional no-op exporter.
    }
}

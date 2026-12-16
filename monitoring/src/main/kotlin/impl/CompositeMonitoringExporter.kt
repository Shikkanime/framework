package fr.shikkanime.monitoring.impl

import fr.shikkanime.monitoring.MonitoringExporter
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot

/**
 * Fan-out [MonitoringExporter] forwarding metrics to multiple downstream exporters safely.
 *
 * Failures in one downstream exporter never prevent remaining exporters from receiving metrics.
 */
class CompositeMonitoringExporter(
    private val exporters: List<MonitoringExporter>
) : MonitoringExporter {
    /**
     * Convenience constructor accepting vararg downstream [exporters].
     */
    constructor(vararg exporters: MonitoringExporter) : this(exporters.toList())

    override fun exportRequest(metric: HttpRequestMetric) {
        exporters.forEach { exporter ->
            runCatching { exporter.exportRequest(metric) }
        }
    }

    override fun exportSystemSnapshot(snapshot: SystemMetricsSnapshot) {
        exporters.forEach { exporter ->
            runCatching { exporter.exportSystemSnapshot(snapshot) }
        }
    }

    override fun close() {
        exporters.forEach { exporter ->
            runCatching { exporter.close() }
        }
    }
}

package fr.shikkanime.monitoring.models

import kotlinx.serialization.Serializable

/**
 * Versioned JSON batch payload pushed asynchronously to an external monitoring collector.
 */
@Serializable
data class MonitoringBatchPayload(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val service: String,
    val environment: String,
    val sentAt: String,
    val requests: List<HttpRequestMetric> = emptyList(),
    val system: SystemMetricsSnapshot? = null
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

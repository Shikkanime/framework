package fr.shikkanime.monitoring.models

/**
 * Filter criteria applied when querying recorded HTTP request metrics.
 */
data class MonitoringFilter(
    val service: String? = null,
    val method: String? = null,
    val route: String? = null,
    val minStatusCode: Int? = null,
    val maxStatusCode: Int? = null,
    val minDurationMs: Long? = null,
    val minDbQueries: Int? = null,
    val onlyErrors: Boolean = false,
    val onlySlow: Boolean = false,
    val onlyNPlusOne: Boolean = false,
    val traceId: String? = null
)

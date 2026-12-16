package fr.shikkanime.monitoring.dtos

import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import kotlinx.serialization.Serializable

/**
 * Global service monitoring summary combining HTTP aggregates, top slow routes, and JVM health.
 */
@Serializable
data class MonitoringOverviewDto(
    val service: String,
    val environment: String,
    val totalRequests: Long,
    val errorCount: Long,
    val errorRate: Double,
    val slowRequestCount: Long,
    val nPlusOneCount: Long,
    val avgDurationMs: Double,
    val p50DurationMs: Long,
    val p95DurationMs: Long,
    val p99DurationMs: Long,
    val totalRequestBytes: Long,
    val totalResponseBytes: Long,
    val totalDbQueries: Long,
    val topSlowRoutes: List<RouteStatsDto>,
    val system: SystemMetricsSnapshot
)

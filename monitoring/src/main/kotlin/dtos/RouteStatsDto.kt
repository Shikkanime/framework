package fr.shikkanime.monitoring.dtos

import kotlinx.serialization.Serializable

/**
 * Aggregated latency, size, CPU, memory allocation, and database statistics for a route template.
 */
@Serializable
data class RouteStatsDto(
    val method: String,
    val route: String,
    val requestCount: Long,
    val errorCount: Long,
    val errorRate: Double,
    val avgDurationMs: Double,
    val p50DurationMs: Long,
    val p95DurationMs: Long,
    val p99DurationMs: Long,
    val maxDurationMs: Long,
    val avgRequestBytes: Long,
    val avgResponseBytes: Long,
    val avgCpuTimeMs: Double?,
    val avgAllocatedBytes: Long?,
    val avgDbQueries: Double,
    val maxDbQueries: Int,
    val nPlusOneCount: Long
)

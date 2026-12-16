package fr.shikkanime.monitoring.models

import kotlinx.serialization.Serializable

/**
 * Connection pool utilization metrics for one registered database pool.
 */
@Serializable
data class DatabasePoolMetric(
    val poolName: String,
    val activeConnections: Int,
    val idleConnections: Int,
    val totalConnections: Int,
    val threadsAwaitingConnection: Int,
    val maxPoolSize: Int
)

/**
 * Cumulative lookup metrics for one logical two-level cache bucket.
 */
@Serializable
data class CacheBucketMetric(
    val bucket: String,
    val l1Hits: Long,
    val l2Hits: Long,
    val misses: Long,
    val hitRate: Double
)

/**
 * Point-in-time JVM, host CPU, concurrency, database pool, and cache metrics snapshot.
 */
@Serializable
data class SystemMetricsSnapshot(
    val service: String,
    val environment: String,
    val timestamp: String,
    val uptimeMs: Long,
    val availableProcessors: Int,
    val processCpuLoad: Double? = null,
    val systemCpuLoad: Double? = null,
    val heapUsedBytes: Long,
    val heapCommittedBytes: Long,
    val heapMaxBytes: Long,
    val nonHeapUsedBytes: Long,
    val threadCount: Int,
    val peakThreadCount: Int,
    val daemonThreadCount: Int,
    val gcCollections: Long,
    val gcTimeMs: Long,
    val inFlightRequests: Int,
    val databasePools: List<DatabasePoolMetric> = emptyList(),
    val cacheBuckets: List<CacheBucketMetric> = emptyList()
)

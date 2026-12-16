package fr.shikkanime.monitoring.internal

import fr.shikkanime.core.telemetry.TelemetryRegistry
import fr.shikkanime.monitoring.models.CacheBucketMetric
import fr.shikkanime.monitoring.models.DatabasePoolMetric
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import java.lang.management.ManagementFactory
import java.time.Instant

/**
 * Reads JVM CPU time, TLAB thread allocations, GC, memory, and registered infrastructure pools.
 */
internal object JvmResourceMonitor {
    private val sunThreadMxBean: com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.apply {
                runCatching {
                    if (isThreadCpuTimeSupported && !isThreadCpuTimeEnabled)
                        isThreadCpuTimeEnabled = true
                }
                runCatching {
                    if (isThreadAllocatedMemorySupported && !isThreadAllocatedMemoryEnabled)
                        isThreadAllocatedMemoryEnabled = true
                }
            }

    private val sunOsMxBean: com.sun.management.OperatingSystemMXBean? =
        ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

    /**
     * Returns cumulative CPU time consumed by the current OS thread in nanoseconds, or `-1L` when
     * unsupported.
     *
     * @return current thread CPU time in nanoseconds, or `-1L`.
     */
    fun currentThreadCpuTimeNanos(): Long {
        val bean = sunThreadMxBean ?: return -1L
        if (!bean.isThreadCpuTimeEnabled)
            return -1L
        return runCatching { bean.currentThreadCpuTime }
            .getOrDefault(-1L)
    }

    /**
     * Returns cumulative heap bytes allocated by the current OS thread, or `-1L` when unsupported.
     *
     * @return current thread allocated heap bytes, or `-1L`.
     */
    fun currentThreadAllocatedBytes(): Long {
        val bean = sunThreadMxBean ?: return -1L
        if (!bean.isThreadAllocatedMemoryEnabled)
            return -1L
        val threadId = Thread.currentThread()
            .threadId()
        return runCatching { bean.getThreadAllocatedBytes(threadId) }
            .getOrDefault(-1L)
    }

    /**
     * Collects a live [SystemMetricsSnapshot] covering JVM memory, CPU load, threads, GC, active
     * HTTP concurrency, HikariCP pools, and cache buckets.
     *
     * @param service emitting service name.
     * @param environment deployment environment name.
     * @param inFlightRequests number of HTTP requests currently executing.
     * @return freshly collected [SystemMetricsSnapshot].
     */
    fun collectSystemSnapshot(
        service: String,
        environment: String,
        inFlightRequests: Int
    ): SystemMetricsSnapshot {
        val runtimeBean = ManagementFactory.getRuntimeMXBean()
        val memoryBean = ManagementFactory.getMemoryMXBean()
        val threadBean = ManagementFactory.getThreadMXBean()
        val gcBeans = ManagementFactory.getGarbageCollectorMXBeans()
        val heap = memoryBean.heapMemoryUsage
        val nonHeap = memoryBean.nonHeapMemoryUsage

        return SystemMetricsSnapshot(
            service = service,
            environment = environment,
            timestamp = Instant.now()
                .toString(),
            uptimeMs = runtimeBean.uptime,
            availableProcessors = Runtime.getRuntime()
                .availableProcessors(),
            processCpuLoad = sunOsMxBean?.processCpuLoad
                ?.takeIf { it >= 0.0 },
            systemCpuLoad = sunOsMxBean?.cpuLoad
                ?.takeIf { it >= 0.0 },
            heapUsedBytes = heap.used,
            heapCommittedBytes = heap.committed,
            heapMaxBytes = heap.max,
            nonHeapUsedBytes = nonHeap.used,
            threadCount = threadBean.threadCount,
            peakThreadCount = threadBean.peakThreadCount,
            daemonThreadCount = threadBean.daemonThreadCount,
            gcCollections = gcBeans.sumOf { bean -> bean.collectionCount.coerceAtLeast(0L) },
            gcTimeMs = gcBeans.sumOf { bean -> bean.collectionTime.coerceAtLeast(0L) },
            inFlightRequests = inFlightRequests,
            databasePools = TelemetryRegistry.snapshotDatabasePools()
                .map { pool ->
                    DatabasePoolMetric(
                        poolName = pool.poolName,
                        activeConnections = pool.activeConnections,
                        idleConnections = pool.idleConnections,
                        totalConnections = pool.totalConnections,
                        threadsAwaitingConnection = pool.threadsAwaitingConnection,
                        maxPoolSize = pool.maxPoolSize
                    )
                },
            cacheBuckets = TelemetryRegistry.snapshotCacheBuckets()
                .map { bucket ->
                    val served = bucket.l1Hits + bucket.l2Hits
                    val total = served + bucket.misses
                    val hitRate = if (total == 0L)
                        0.0
                    else
                        served.toDouble() / total.toDouble()
                    CacheBucketMetric(
                        bucket = bucket.bucket,
                        l1Hits = bucket.l1Hits,
                        l2Hits = bucket.l2Hits,
                        misses = bucket.misses,
                        hitRate = hitRate
                    )
                }
        )
    }
}

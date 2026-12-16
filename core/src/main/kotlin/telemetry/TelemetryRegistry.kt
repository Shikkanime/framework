package fr.shikkanime.core.telemetry

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Outcome category of a two-level cache lookup.
 */
enum class CacheOutcome {
    L1_HIT,
    L2_HIT,
    MISS
}

/**
 * Immutable cumulative counters for one logical cache bucket.
 */
data class CacheBucketSnapshot(
    val bucket: String,
    val l1Hits: Long,
    val l2Hits: Long,
    val misses: Long
)

/**
 * Point-in-time metrics snapshot for one database connection pool.
 */
data class DatabasePoolSnapshot(
    val poolName: String,
    val activeConnections: Int,
    val idleConnections: Int,
    val totalConnections: Int,
    val threadsAwaitingConnection: Int,
    val maxPoolSize: Int
)

/**
 * Lazy callback supplying pool metrics for one registered database pool, or `null` when unavailable.
 */
fun interface DatabasePoolMetricsProvider {
    /**
     * Captures the current pool state, or returns `null` when the pool is closed or uninitialized.
     *
     * @return current [DatabasePoolSnapshot], or `null`.
     */
    fun snapshot(): DatabasePoolSnapshot?
}

/**
 * Process-wide registry of lightweight infrastructure telemetry providers and counters.
 */
object TelemetryRegistry {
    private class CacheBucketCounters {
        val l1Hits = AtomicLong(0L)
        val l2Hits = AtomicLong(0L)
        val misses = AtomicLong(0L)
    }

    private val poolProviders = CopyOnWriteArrayList<DatabasePoolMetricsProvider>()
    private val cacheBuckets = ConcurrentHashMap<String, CacheBucketCounters>()

    /**
     * Registers [provider] so system snapshots include metrics from that connection pool.
     *
     * @param provider pool metrics callback to register.
     */
    fun registerDatabasePool(provider: DatabasePoolMetricsProvider) {
        poolProviders.addIfAbsent(provider)
    }

    /**
     * Removes [provider] when a database pool shuts down.
     *
     * @param provider previously registered pool metrics callback.
     */
    fun unregisterDatabasePool(provider: DatabasePoolMetricsProvider) {
        poolProviders.remove(provider)
    }

    /**
     * Collects snapshots from every currently active database pool provider.
     *
     * @return list of non-null [DatabasePoolSnapshot] entries.
     */
    fun snapshotDatabasePools(): List<DatabasePoolSnapshot> =
        poolProviders.mapNotNull { provider ->
            runCatching { provider.snapshot() }
                .getOrNull()
        }

    /**
     * Increments global cache outcome counters for [bucket].
     *
     * @param bucket logical cache bucket name.
     * @param outcome lookup outcome recorded by the cache layer.
     */
    fun recordCacheEvent(bucket: String, outcome: CacheOutcome) {
        val counters = cacheBuckets.computeIfAbsent(bucket) { CacheBucketCounters() }
        when (outcome) {
            CacheOutcome.L1_HIT -> counters.l1Hits.incrementAndGet()
            CacheOutcome.L2_HIT -> counters.l2Hits.incrementAndGet()
            CacheOutcome.MISS -> counters.misses.incrementAndGet()
        }
    }

    /**
     * Returns cumulative cache counters sorted alphabetically by bucket name.
     *
     * @return snapshot list of all recorded cache buckets.
     */
    fun snapshotCacheBuckets(): List<CacheBucketSnapshot> =
        cacheBuckets.entries
            .sortedBy(Map.Entry<String, CacheBucketCounters>::key)
            .map { (bucket, counters) ->
                CacheBucketSnapshot(
                    bucket = bucket,
                    l1Hits = counters.l1Hits.get(),
                    l2Hits = counters.l2Hits.get(),
                    misses = counters.misses.get()
                )
            }

    /**
     * Clears accumulated global cache bucket counters, primarily for isolated test runs.
     */
    fun resetCacheCounters() {
        cacheBuckets.clear()
    }
}

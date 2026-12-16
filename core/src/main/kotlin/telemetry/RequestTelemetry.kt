package fr.shikkanime.core.telemetry

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable snapshot of per-request telemetry counters collected across framework layers.
 */
data class RequestTelemetrySnapshot(
    val requestBytes: Long,
    val responseBytes: Long,
    val cpuTimeNanos: Long,
    val allocatedBytes: Long,
    val dbQueryCount: Int,
    val dbDurationNanos: Long,
    val dbTransactionCount: Int,
    val dbRollbackCount: Int,
    val cacheL1Hits: Int,
    val cacheL2Hits: Int,
    val cacheMisses: Int
)

/**
 * Thread-safe accumulator of runtime metrics for a single active request or background job.
 *
 * Designed to live in `:core` with zero external dependencies so `:ktor`, `:exposed`, `:cache`, and
 * `:monitoring` record metrics for the active execution without cross-module coupling.
 */
class RequestTelemetry {
    private val requestBytesCounter = AtomicLong(0L)
    private val responseBytesCounter = AtomicLong(0L)
    private val cpuTimeNanosCounter = AtomicLong(0L)
    private val allocatedBytesCounter = AtomicLong(0L)
    private val dbQueryCounter = AtomicInteger(0)
    private val dbDurationNanosCounter = AtomicLong(0L)
    private val dbTransactionCounter = AtomicInteger(0)
    private val dbRollbackCounter = AtomicInteger(0)
    private val cacheL1HitsCounter = AtomicInteger(0)
    private val cacheL2HitsCounter = AtomicInteger(0)
    private val cacheMissesCounter = AtomicInteger(0)

    /**
     * Adds [bytes] read from the incoming request stream when positive.
     *
     * @param bytes number of incoming bytes observed.
     */
    fun recordRequestBytes(bytes: Long) {
        if (bytes > 0L)
            requestBytesCounter.addAndGet(bytes)
    }

    /**
     * Sets the known incoming request payload size in bytes when provided ahead of streaming.
     *
     * @param bytes known content length in bytes.
     */
    fun setRequestBytes(bytes: Long) {
        if (bytes >= 0L)
            requestBytesCounter.set(bytes)
    }

    /**
     * Records the outgoing response payload size in bytes when non-negative.
     *
     * @param bytes response payload size in bytes.
     */
    fun recordResponseBytes(bytes: Long) {
        if (bytes >= 0L)
            responseBytesCounter.set(bytes)
    }

    /**
     * Accumulates thread CPU time consumed during coroutine execution segments.
     *
     * @param nanos elapsed CPU time delta in nanoseconds.
     */
    fun addCpuTimeNanos(nanos: Long) {
        if (nanos > 0L)
            cpuTimeNanosCounter.addAndGet(nanos)
    }

    /**
     * Accumulates heap memory allocated during coroutine execution segments.
     *
     * @param bytes allocated heap bytes delta.
     */
    fun addAllocatedBytes(bytes: Long) {
        if (bytes > 0L)
            allocatedBytesCounter.addAndGet(bytes)
    }

    /**
     * Records completion of one SQL statement executed against the database.
     *
     * @param durationNanos statement execution time in nanoseconds.
     */
    fun recordDbQuery(durationNanos: Long) {
        dbQueryCounter.incrementAndGet()
        if (durationNanos > 0L)
            dbDurationNanosCounter.addAndGet(durationNanos)
    }

    /**
     * Records completion of one top-level database transaction.
     *
     * @param rolledBack `true` when the transaction ended in rollback.
     */
    fun recordDbTransaction(rolledBack: Boolean) {
        dbTransactionCounter.incrementAndGet()
        if (rolledBack)
            dbRollbackCounter.incrementAndGet()
    }

    /**
     * Records an in-memory L1 cache hit for the active execution.
     */
    fun recordCacheL1Hit() {
        cacheL1HitsCounter.incrementAndGet()
    }

    /**
     * Records a distributed L2 cache hit for the active execution.
     */
    fun recordCacheL2Hit() {
        cacheL2HitsCounter.incrementAndGet()
    }

    /**
     * Records a full L1+L2 cache miss for the active execution.
     */
    fun recordCacheMiss() {
        cacheMissesCounter.incrementAndGet()
    }

    /**
     * Captures a point-in-time immutable [RequestTelemetrySnapshot] of all accumulated counters.
     *
     * @return immutable snapshot of current telemetry metrics.
     */
    fun snapshot(): RequestTelemetrySnapshot =
        RequestTelemetrySnapshot(
            requestBytes = requestBytesCounter.get(),
            responseBytes = responseBytesCounter.get(),
            cpuTimeNanos = cpuTimeNanosCounter.get(),
            allocatedBytes = allocatedBytesCounter.get(),
            dbQueryCount = dbQueryCounter.get(),
            dbDurationNanos = dbDurationNanosCounter.get(),
            dbTransactionCount = dbTransactionCounter.get(),
            dbRollbackCount = dbRollbackCounter.get(),
            cacheL1Hits = cacheL1HitsCounter.get(),
            cacheL2Hits = cacheL2HitsCounter.get(),
            cacheMisses = cacheMissesCounter.get()
        )
}

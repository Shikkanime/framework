package fr.shikkanime.monitoring.models

import kotlinx.serialization.Serializable

/**
 * Privacy-minimized monitoring record captured for a single handled HTTP server request.
 */
@Serializable
data class HttpRequestMetric(
    val service: String,
    val environment: String,
    val timestamp: String,
    val method: String,
    val route: String,
    val statusCode: Int? = null,
    val durationMs: Long,
    val durationNanos: Long,
    val requestBytes: Long,
    val responseBytes: Long,
    val cpuTimeNanos: Long? = null,
    val allocatedBytes: Long? = null,
    val dbQueryCount: Int = 0,
    val dbDurationMs: Long = 0L,
    val dbTransactionCount: Int = 0,
    val dbRollbackCount: Int = 0,
    val cacheL1Hits: Int = 0,
    val cacheL2Hits: Int = 0,
    val cacheMisses: Int = 0,
    val errorType: String? = null,
    val traceId: String? = null,
    val spanId: String? = null,
    val slow: Boolean = false,
    val nPlusOneSuspected: Boolean = false
)

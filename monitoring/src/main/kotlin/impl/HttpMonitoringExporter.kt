package fr.shikkanime.monitoring.impl

import fr.shikkanime.core.LoggerFactory
import fr.shikkanime.ktor.tracing.isValidServiceName
import fr.shikkanime.ktor.tracing.resolveDefaultService
import fr.shikkanime.monitoring.MonitoringExporter
import fr.shikkanime.monitoring.isValidEnvironmentName
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringBatchPayload
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import fr.shikkanime.monitoring.resolveDefaultEnvironment
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Configuration settings for [HttpMonitoringExporter].
 */
data class HttpMonitoringExporterConfig(
    val endpointUrl: String,
    val service: String = resolveDefaultService(),
    val environment: String = resolveDefaultEnvironment(),
    val apiKey: String? = null,
    val authHeaderName: String = DEFAULT_AUTH_HEADER,
    val authScheme: String? = DEFAULT_AUTH_SCHEME,
    val maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val httpClient: HttpClient? = null
) {
    companion object {
        private const val DEFAULT_AUTH_HEADER = "Authorization"
        private const val DEFAULT_AUTH_SCHEME = "Bearer"
        private const val DEFAULT_MAX_BATCH_SIZE = 100
        private const val DEFAULT_FLUSH_INTERVAL_MS = 5_000L
        private const val DEFAULT_MAX_QUEUE_SIZE = 4_096
        private const val DEFAULT_MAX_RETRIES = 2
        private const val DEFAULT_RETRY_BACKOFF_MS = 250L
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 5_000L
    }

    init {
        require(endpointUrl.startsWith("http://") || endpointUrl.startsWith("https://")) {
            "endpointUrl must start with http:// or https://"
        }
        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(isValidEnvironmentName(environment)) {
            "environment must match [A-Za-z0-9._-]{1,64}"
        }
        require(maxBatchSize > 0) { "maxBatchSize must be positive" }
        require(flushIntervalMs > 0L) { "flushIntervalMs must be positive" }
        require(maxQueueSize > 0) { "maxQueueSize must be positive" }
        require(maxRetries >= 0) { "maxRetries must be non-negative" }
        require(retryBackoffMs >= 0L) { "retryBackoffMs must be non-negative" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be positive" }
    }
}

/**
 * Non-blocking batched HTTP JSON exporter pushing [MonitoringBatchPayload] batches to an external
 * monitoring collector.
 *
 * Uses a bounded ring buffer (`BufferOverflow.DROP_OLDEST`) so telemetry collection never blocks or
 * crashes HTTP request handling even when the remote collector is unreachable.
 */
class HttpMonitoringExporter(
    private val config: HttpMonitoringExporterConfig
) : MonitoringExporter {
    companion object {
        private const val FLUSH_CLOSE_TIMEOUT_MS = 2_000L

        private val logger = LoggerFactory.getLogger(HttpMonitoringExporter::class.java)
        private val wireJson: Json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            explicitNulls = false
            prettyPrint = false
        }
    }

    private val ownsHttpClient = config.httpClient == null
    private val httpClient: HttpClient = config.httpClient ?: createDefaultClient(config.requestTimeoutMs)
    private val queue = Channel<HttpRequestMetric>(
        capacity = config.maxQueueSize,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val latestSnapshot = AtomicReference<SystemMetricsSnapshot?>(null)
    private val droppedCounter = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerJob = scope.launch { runBatchLoop() }

    val droppedCount: Long
        get() =
            droppedCounter.get()

    /**
     * Convenience constructor accepting an ingestion URL and API key directly.
     */
    constructor(
        endpointUrl: String,
        apiKey: String? = null
    ) : this(HttpMonitoringExporterConfig(endpointUrl = endpointUrl, apiKey = apiKey))

    /**
     * Builds the default OkHttp client bounded by [timeoutMs] when callers do not supply one.
     *
     * @param timeoutMs connect and read timeout in milliseconds.
     * @return configured [HttpClient] instance.
     */
    private fun createDefaultClient(timeoutMs: Long): HttpClient =
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                }
            }
        }

    override fun exportRequest(metric: HttpRequestMetric) {
        if (closed.get())
            return

        val result = queue.trySend(metric)
        if (!result.isSuccess)
            droppedCounter.incrementAndGet()
    }

    override fun exportSystemSnapshot(snapshot: SystemMetricsSnapshot) {
        if (!closed.get())
            latestSnapshot.set(snapshot)
    }

    /**
     * Background loop polling queued metrics and flushing batches on size limit or time interval.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runBatchLoop() {
        val batch = ArrayList<HttpRequestMetric>(config.maxBatchSize)
        var lastFlushMs = System.currentTimeMillis()

        while (!closed.get() || !queue.isEmpty) {
            drainAvailable(batch)
            val nowMs = System.currentTimeMillis()
            val intervalElapsed = nowMs - lastFlushMs >= config.flushIntervalMs
            val pendingSnapshot = latestSnapshot.get()
            val shouldFlush = batch.size >= config.maxBatchSize ||
                (intervalElapsed && (batch.isNotEmpty() || pendingSnapshot != null))

            if (shouldFlush) {
                flushBatch(batch, latestSnapshot.getAndSet(null))
                batch.clear()
                lastFlushMs = nowMs
            } else {
                val polled = withTimeoutOrNull(config.flushIntervalMs) {
                    queue.receiveCatching()
                        .getOrNull()
                }
                if (polled != null)
                    batch.add(polled)
            }
        }

        drainRemainingAndFlush(batch)
    }

    /**
     * Moves currently buffered metrics into [batch] up to `maxBatchSize` without suspending.
     *
     * @param batch reusable batch buffer.
     */
    private fun drainAvailable(batch: MutableList<HttpRequestMetric>) {
        while (batch.size < config.maxBatchSize) {
            val item = queue.tryReceive()
                .getOrNull() ?: break
            batch.add(item)
        }
    }

    /**
     * Flushes any leftover buffered metrics or system snapshot when the worker shuts down.
     *
     * @param batch reusable batch buffer possibly carrying un-sent metrics.
     */
    private suspend fun drainRemainingAndFlush(batch: MutableList<HttpRequestMetric>) {
        while (true) {
            drainAvailable(batch)
            val snapshot = latestSnapshot.getAndSet(null)
            if (batch.isEmpty() && snapshot == null)
                break
            flushBatch(batch, snapshot)
            batch.clear()
        }
    }

    /**
     * Serializes [requests] and optional [snapshot] and sends them with bounded retry backoff.
     *
     * @param requests batch of HTTP request metrics.
     * @param snapshot latest system snapshot if available.
     */
    private suspend fun flushBatch(
        requests: List<HttpRequestMetric>,
        snapshot: SystemMetricsSnapshot?
    ) {
        if (requests.isEmpty() && snapshot == null)
            return

        val payload = MonitoringBatchPayload(
            service = config.service,
            environment = config.environment,
            sentAt = Instant.now()
                .toString(),
            requests = requests.toList(),
            system = snapshot
        )
        val bodyText = wireJson.encodeToString(payload)

        for (attempt in 0..config.maxRetries) {
            if (sendOnce(bodyText))
                return
            if (attempt < config.maxRetries && config.retryBackoffMs > 0L)
                delay(config.retryBackoffMs * (attempt + 1))
        }
        droppedCounter.addAndGet(requests.size.toLong())
    }

    /**
     * Sends a single serialized JSON batch payload to the configured collector endpoint.
     *
     * @param bodyText JSON-encoded [MonitoringBatchPayload].
     * @return `true` when the collector responded with a 2xx HTTP status code.
     */
    private suspend fun sendOnce(bodyText: String): Boolean =
        runCatching {
            val response = httpClient.post(config.endpointUrl) {
                contentType(ContentType.Application.Json)
                applyAuthHeader(this)
                setBody(bodyText)
            }
            if (!response.status.isSuccess()) {
                logger.warning("Monitoring collector returned HTTP ${response.status.value}")
                return@runCatching false
            }
            true
        }
            .onFailure { error ->
                logger.warning("Monitoring push failed (${error::class.simpleName}): ${error.message}")
            }
            .getOrDefault(false)

    /**
     * Attaches the configured authentication header when [HttpMonitoringExporterConfig.apiKey] is set.
     *
     * @param builder outgoing HTTP request builder.
     */
    private fun applyAuthHeader(builder: io.ktor.client.request.HttpRequestBuilder) {
        val token = config.apiKey?.takeIf(String::isNotBlank) ?: return
        val headerValue = if (config.authScheme.isNullOrBlank())
            token
        else
            "${config.authScheme} $token"
        builder.header(config.authHeaderName, headerValue)
    }

    /**
     * Triggers an immediate drain and close, waiting up to 2 seconds for queued batches to flush.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true))
            return

        queue.close()
        runBlocking {
            withTimeoutOrNull(FLUSH_CLOSE_TIMEOUT_MS) {
                workerJob.join()
            }
        }
        scope.cancel()
        if (ownsHttpClient)
            httpClient.close()
    }
}

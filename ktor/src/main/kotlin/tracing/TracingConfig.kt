package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.tracing.impl.NoopSpanExporter
import io.ktor.server.application.ApplicationCall
import java.util.concurrent.ThreadLocalRandom

private const val HTTP_SERVER_ERROR_THRESHOLD = 500
private val SERVICE_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
private val INVALID_SERVICE_CHARS = Regex("[^A-Za-z0-9._-]")

/**
 * Configuration for W3C distributed tracing installed by `configureTracing()` and
 * `configureDefaultModules()`.
 *
 * By default, W3C `traceparent` propagation is enabled while `exporter` defaults to
 * [NoopSpanExporter] so applications and tests perform zero disk or network I/O unless a sink
 * is explicitly configured.
 */
data class TracingConfig(
    val enabled: Boolean = true,
    val service: String = resolveDefaultService(),
    val exporter: SpanExporter = NoopSpanExporter,
    val sampleRate: Double = DEFAULT_SAMPLE_RATE,
    val alwaysSampleErrors: Boolean = true,
    val slowThresholdMs: Long? = DEFAULT_SLOW_THRESHOLD_MS,
    val excludedPathPrefixes: Set<String> = DEFAULT_EXCLUDED_PATH_PREFIXES,
    val exposeCorsHeaders: Boolean = true,
    val closeExporterOnStop: Boolean = true,
    val correlationIdResolver: ((ApplicationCall) -> String?)? = null,
    val maxAttributes: Int = DEFAULT_MAX_ATTRIBUTES,
    val maxAttributeValueLength: Int = DEFAULT_MAX_ATTRIBUTE_VALUE_LENGTH
) {
    companion object {
        private const val DEFAULT_SAMPLE_RATE = 1.0
        private const val DEFAULT_SLOW_THRESHOLD_MS = 1_000L
        private const val DEFAULT_MAX_ATTRIBUTES = 16
        private const val DEFAULT_MAX_ATTRIBUTE_VALUE_LENGTH = 128

        val DEFAULT_EXCLUDED_PATH_PREFIXES: Set<String> = setOf("/health", "/swagger", "/v1/traces")
    }

    init {
        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(sampleRate in 0.0..1.0) { "sampleRate must be between 0.0 and 1.0" }
        require(slowThresholdMs == null || slowThresholdMs >= 0L) {
            "slowThresholdMs must be non-negative"
        }
        require(maxAttributes >= 0) { "maxAttributes must be non-negative" }
        require(maxAttributeValueLength >= 1) { "maxAttributeValueLength must be at least 1" }
    }
}

/**
 * Validates whether [value] is safe to use as a tracing service name and directory segment.
 *
 * @param value candidate service name.
 * @return `true` when [value] matches `[A-Za-z0-9._-]{1,64}` and contains no path traversal.
 */
fun isValidServiceName(value: String): Boolean =
    SERVICE_NAME_PATTERN.matches(value) && value != "." && value != ".."

/**
 * Resolves the default service name from `SHIKKANIME_SERVICE`, then `MODULE_NAME`, then `"default"`.
 *
 * @return sanitized service name safe for spans and filesystem directories.
 */
fun resolveDefaultService(): String {
    val raw = System.getenv("SHIKKANIME_SERVICE")
        ?.takeIf(String::isNotBlank)
        ?: System.getenv("MODULE_NAME")
            ?.takeIf(String::isNotBlank)
        ?: "default"
    val sanitized = raw.trim()
        .replace(INVALID_SERVICE_CHARS, "_")
        .take(64)
    return if (isValidServiceName(sanitized))
        sanitized
    else
        "default"
}

/**
 * Evaluates head-sampling probability for newly created root traces.
 *
 * @param sampleRate probability in `0.0..1.0`.
 * @return `true` when the root trace should carry the sampled flag.
 */
internal fun shouldHeadSample(sampleRate: Double): Boolean =
    when {
        sampleRate >= 1.0 -> true
        sampleRate <= 0.0 -> false
        else -> ThreadLocalRandom.current()
            .nextDouble() < sampleRate
    }

/**
 * Tells whether an outcome represents an error based on [errorType] or HTTP [statusCode].
 *
 * @param statusCode HTTP response status code, or `null`.
 * @param errorType sanitized exception simple class name, or `null`.
 * @return `true` when an error or HTTP 5xx status occurred.
 */
private fun isErrorOutcome(statusCode: Int?, errorType: String?): Boolean =
    errorType != null || (statusCode != null && statusCode >= HTTP_SERVER_ERROR_THRESHOLD)

/**
 * Evaluates tail-sampling rules combining the trace's sampled flag with error and slow overrides.
 *
 * @param sampled whether the trace was sampled at head.
 * @param alwaysSampleErrors forces export on error or HTTP 5xx outcomes.
 * @param slowThresholdMs forces export when [durationMs] reaches this threshold, or `null`.
 * @param durationMs measured span duration in milliseconds.
 * @param statusCode HTTP response status code, or `null`.
 * @param errorType sanitized exception simple class name, or `null`.
 * @return `true` when the completed span must be exported.
 */
internal fun shouldExportSpan(
    sampled: Boolean,
    alwaysSampleErrors: Boolean,
    slowThresholdMs: Long?,
    durationMs: Long,
    statusCode: Int?,
    errorType: String?
): Boolean =
    sampled ||
        (alwaysSampleErrors && isErrorOutcome(statusCode, errorType)) ||
        (slowThresholdMs != null && durationMs >= slowThresholdMs)

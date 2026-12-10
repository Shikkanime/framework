package fr.shikkanime.ktor.tracing

import io.ktor.server.application.ApplicationCall

private val SERVICE_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
private val INVALID_SERVICE_CHARS = Regex("[^A-Za-z0-9._-]")

/**
 * Configuration for W3C distributed tracing installed by `configureTracing()` and
 * `configureDefaultModules()`.
 *
 * By default, W3C `traceparent` propagation is enabled while [exporter] defaults to
 * [NoopSpanExporter] so applications and tests perform zero disk or network I/O unless a sink
 * such as [JsonlSpanStore] or [InMemorySpanStore] is explicitly configured.
 *
 * @property enabled disables both propagation and span export when `false`.
 * @property service logical service name recorded on emitted spans (`[A-Za-z0-9._-]{1,64}`).
 * @property exporter non-blocking sink receiving completed spans.
 * @property sampleRate head-sampling probability in `0.0..1.0` applied when creating root traces.
 * @property alwaysSampleErrors forces export of error or 5xx spans even when unsampled at head.
 * @property slowThresholdMs forces export when duration reaches this threshold in ms, or `null`.
 * @property excludedPathPrefixes request path prefixes excluded from tracing.
 * @property exposeCorsHeaders allows and exposes W3C `traceparent`/`tracestate` headers in CORS.
 * @property closeExporterOnStop closes [exporter] automatically when the Ktor application stops.
 * @property correlationIdResolver optional callback deriving a validated correlation id per call.
 * @property maxAttributes maximum number of custom attributes allowed on internal spans.
 * @property maxAttributeValueLength maximum character length retained per attribute value.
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
    init {
        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(sampleRate in 0.0..1.0) { "sampleRate must be between 0.0 and 1.0" }
        require(slowThresholdMs == null || slowThresholdMs >= 0L) {
            "slowThresholdMs must be non-negative"
        }
        require(maxAttributes >= 0) { "maxAttributes must be non-negative" }
        require(maxAttributeValueLength >= 1) { "maxAttributeValueLength must be at least 1" }
    }

    companion object {
        private const val DEFAULT_SAMPLE_RATE = 1.0
        private const val DEFAULT_SLOW_THRESHOLD_MS = 1_000L
        private const val DEFAULT_MAX_ATTRIBUTES = 16
        private const val DEFAULT_MAX_ATTRIBUTE_VALUE_LENGTH = 128

        /** Default path prefixes ignored by server request tracing. */
        val DEFAULT_EXCLUDED_PATH_PREFIXES: Set<String> = setOf("/health", "/swagger", "/v1/traces")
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
    val raw = System.getenv("SHIKKANIME_SERVICE")?.takeIf(String::isNotBlank)
        ?: System.getenv("MODULE_NAME")?.takeIf(String::isNotBlank)
        ?: "default"
    val sanitized = raw.trim().replace(INVALID_SERVICE_CHARS, "_").take(64)
    return if (isValidServiceName(sanitized)) sanitized else "default"
}

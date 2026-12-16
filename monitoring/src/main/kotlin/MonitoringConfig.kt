package fr.shikkanime.monitoring

import fr.shikkanime.ktor.tracing.isValidServiceName
import fr.shikkanime.ktor.tracing.resolveDefaultService
import fr.shikkanime.monitoring.impl.NoopMonitoringExporter
import java.util.concurrent.ThreadLocalRandom

private val ENV_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
private val INVALID_ENV_CHARS = Regex("[^A-Za-z0-9._-]")

/**
 * Configuration for native HTTP, resource, database, and cache monitoring installed by
 * `configureMonitoring()`.
 *
 * Defaults track request latency, request/response sizes, database query counts, cache outcomes,
 * and coroutine CPU/allocation deltas while using [NoopMonitoringExporter] so tests and minimal
 * servers perform zero external I/O unless an exporter is explicitly configured.
 */
data class MonitoringConfig(
    val enabled: Boolean = true,
    val service: String = resolveDefaultService(),
    val environment: String = resolveDefaultEnvironment(),
    val exporter: MonitoringExporter = NoopMonitoringExporter,
    val trackCpuAndMemory: Boolean = true,
    val resourceSampleRate: Double = DEFAULT_RESOURCE_SAMPLE_RATE,
    val measureChunkedRequestBody: Boolean = true,
    val slowRequestThresholdMs: Long = DEFAULT_SLOW_THRESHOLD_MS,
    val maxDbQueriesWarning: Int = DEFAULT_MAX_DB_QUERIES_WARNING,
    val excludedPathPrefixes: Set<String> = DEFAULT_EXCLUDED_PATH_PREFIXES,
    val closeExporterOnStop: Boolean = true,
    val systemSnapshotIntervalMs: Long? = null
) {
    companion object {
        private const val DEFAULT_RESOURCE_SAMPLE_RATE = 1.0
        private const val DEFAULT_SLOW_THRESHOLD_MS = 1_000L
        private const val DEFAULT_MAX_DB_QUERIES_WARNING = 15
        private const val MIN_SYSTEM_SNAPSHOT_INTERVAL_MS = 1_000L

        val DEFAULT_EXCLUDED_PATH_PREFIXES: Set<String> = setOf(
            "/health",
            "/swagger",
            "/v1/traces",
            "/v1/monitoring"
        )
    }

    init {
        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(isValidEnvironmentName(environment)) {
            "environment must match [A-Za-z0-9._-]{1,64}"
        }
        require(resourceSampleRate in 0.0..1.0) {
            "resourceSampleRate must be between 0.0 and 1.0"
        }
        require(slowRequestThresholdMs >= 0L) { "slowRequestThresholdMs must be non-negative" }
        require(maxDbQueriesWarning >= 0) { "maxDbQueriesWarning must be non-negative" }
        require(
            systemSnapshotIntervalMs == null ||
                systemSnapshotIntervalMs >= MIN_SYSTEM_SNAPSHOT_INTERVAL_MS
        ) {
            "systemSnapshotIntervalMs must be null or at least 1000 ms"
        }
    }
}

/**
 * Validates whether [value] is safe to use as an environment identifier.
 *
 * @param value candidate environment name.
 * @return `true` when [value] matches `[A-Za-z0-9._-]{1,64}` without path traversal segments.
 */
fun isValidEnvironmentName(value: String): Boolean =
    ENV_NAME_PATTERN.matches(value) && value != "." && value != ".."

/**
 * Resolves the default environment name from `SHIKKANIME_ENV`, then `APP_ENV`, then `"default"`.
 *
 * @return sanitized environment name safe for monitoring payloads.
 */
fun resolveDefaultEnvironment(): String {
    val raw = System.getenv("SHIKKANIME_ENV")
        ?.takeIf(String::isNotBlank)
        ?: System.getenv("APP_ENV")
            ?.takeIf(String::isNotBlank)
        ?: "default"
    val sanitized = raw.trim()
        .replace(INVALID_ENV_CHARS, "_")
        .take(64)
    return if (isValidEnvironmentName(sanitized))
        sanitized
    else
        "default"
}

/**
 * Evaluates whether per-request CPU and memory allocation tracking should run for a request.
 *
 * @param trackCpuAndMemory global enable flag for CPU and allocation tracking.
 * @param sampleRate sampling probability in `0.0..1.0`.
 * @return `true` when this request should track coroutine CPU and allocation deltas.
 */
internal fun shouldTrackResources(trackCpuAndMemory: Boolean, sampleRate: Double): Boolean {
    if (!trackCpuAndMemory)
        return false
    if (sampleRate >= 1.0)
        return true
    if (sampleRate <= 0.0)
        return false
    return ThreadLocalRandom.current()
        .nextDouble() < sampleRate
}

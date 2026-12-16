package fr.shikkanime.monitoring

import fr.shikkanime.core.LoggerFactory
import fr.shikkanime.core.telemetry.RequestTelemetry
import fr.shikkanime.ktor.ControllerBinder
import fr.shikkanime.ktor.ResponseSizeAttribute
import fr.shikkanime.ktor.ResponseSizeRecorder
import fr.shikkanime.ktor.tracing.formatRouteTemplate
import fr.shikkanime.ktor.tracing.traceContextAttribute
import fr.shikkanime.ktor.tracing.traceErrorAttribute
import fr.shikkanime.monitoring.controllers.MonitoringController
import fr.shikkanime.monitoring.impl.NoopMonitoringExporter
import fr.shikkanime.monitoring.internal.JvmResourceMonitor
import fr.shikkanime.monitoring.internal.RequestTelemetryAttribute
import fr.shikkanime.monitoring.internal.TelemetryCoroutineContextElement
import fr.shikkanime.monitoring.internal.installRequestBodySizeHook
import fr.shikkanime.monitoring.models.HttpRequestMetric
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.route
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

private const val NANOS_PER_MILLI = 1_000_000L
private const val UNMATCHED_ROUTE = "UNMATCHED"

private val monitoringRouteAttribute: AttributeKey<String> = AttributeKey("MonitoringRoute")
private val monitoringSkipAttribute: AttributeKey<Boolean> = AttributeKey("MonitoringSkip")
private val logger = LoggerFactory.getLogger("fr.shikkanime.monitoring")

internal object SkipMonitoringPlugin : RouteScopedPlugin<Unit> by createRouteScopedPlugin(
    name = "ShikkanimeSkipMonitoring",
    body = {
        onCall { call ->
            call.attributes.put(monitoringSkipAttribute, true)
        }
    }
)

/**
 * Checks whether [path] matches any excluded path prefix on segment boundaries.
 *
 * @param path incoming request path without query string.
 * @param prefixes excluded path prefixes from [MonitoringConfig].
 * @return `true` when monitoring must skip [path].
 */
private fun isExcludedPath(path: String, prefixes: Set<String>): Boolean =
    prefixes.any { prefix ->
        if (prefix == "/")
            path == "/"
        else
            path == prefix || path.startsWith("$prefix/")
    }

/**
 * Builds and exports an [HttpRequestMetric] from a finished [call] and its accumulated [telemetry].
 *
 * @param call finished Ktor application call.
 * @param config active monitoring configuration.
 * @param telemetry accumulated per-request counters.
 * @param startedAt UTC ISO-8601 timestamp when processing began.
 * @param durationNanos total request handling duration in nanoseconds.
 * @param trackedResources whether CPU and allocation deltas were collected.
 * @param unhandledError simple class name of any uncaught throwable, or `null`.
 */
private fun recordRequestMetric(
    call: ApplicationCall,
    config: MonitoringConfig,
    telemetry: RequestTelemetry,
    startedAt: String,
    durationNanos: Long,
    trackedResources: Boolean,
    unhandledError: String?
) {
    if (call.attributes.getOrNull(monitoringSkipAttribute) == true)
        return

    val snap = telemetry.snapshot()
    val durationMs = durationNanos / NANOS_PER_MILLI
    val route = call.attributes.getOrNull(monitoringRouteAttribute) ?: UNMATCHED_ROUTE
    val trace = call.attributes.getOrNull(traceContextAttribute)
    val errorType = unhandledError ?: call.attributes.getOrNull(traceErrorAttribute)
    val responseBytes = call.attributes.getOrNull(ResponseSizeAttribute) ?: snap.responseBytes
    val slow = durationMs >= config.slowRequestThresholdMs
    val nPlusOne = snap.dbQueryCount > config.maxDbQueriesWarning

    if (nPlusOne) {
        logger.warning(
            "Potential N+1 detected on ${call.request.httpMethod.value} $route: " +
                "${snap.dbQueryCount} SQL queries (${snap.dbDurationNanos / NANOS_PER_MILLI} ms)"
        )
    }

    if (config.exporter === NoopMonitoringExporter)
        return

    val metric = HttpRequestMetric(
        service = config.service,
        environment = config.environment,
        timestamp = startedAt,
        method = call.request.httpMethod.value,
        route = route,
        statusCode = call.response.status()?.value,
        durationMs = durationMs,
        durationNanos = durationNanos,
        requestBytes = snap.requestBytes,
        responseBytes = responseBytes,
        cpuTimeNanos = snap.cpuTimeNanos.takeIf { trackedResources },
        allocatedBytes = snap.allocatedBytes.takeIf { trackedResources },
        dbQueryCount = snap.dbQueryCount,
        dbDurationMs = snap.dbDurationNanos / NANOS_PER_MILLI,
        dbTransactionCount = snap.dbTransactionCount,
        dbRollbackCount = snap.dbRollbackCount,
        cacheL1Hits = snap.cacheL1Hits,
        cacheL2Hits = snap.cacheL2Hits,
        cacheMisses = snap.cacheMisses,
        errorType = errorType,
        traceId = trace?.traceId,
        spanId = trace?.spanId,
        slow = slow,
        nPlusOneSuspected = nPlusOne
    )
    config.exporter.exportRequest(metric)
}

/**
 * Starts an optional background coroutine emitting periodic [SystemMetricsSnapshot] reports and
 * binds shutdown cleanup onto [ApplicationStopped].
 *
 * @param application Ktor [Application] hosting the monitor lifecycle.
 * @param config active monitoring configuration.
 * @param inFlightRequests atomic counter tracking active concurrent HTTP calls.
 */
private fun registerLifecycleHooks(
    application: Application,
    config: MonitoringConfig,
    inFlightRequests: AtomicInteger
) {
    val snapshotScope = config.systemSnapshotIntervalMs?.let { intervalMs ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            while (isActive) {
                delay(intervalMs)
                val snapshot = JvmResourceMonitor.collectSystemSnapshot(
                    service = config.service,
                    environment = config.environment,
                    inFlightRequests = inFlightRequests.get()
                )
                runCatching { config.exporter.exportSystemSnapshot(snapshot) }
            }
        }
        scope
    }

    application.monitor.subscribe(ApplicationStopped) {
        snapshotScope?.cancel()
        if (config.closeExporterOnStop)
            config.exporter.close()
    }
}

/**
 * Installs native per-request HTTP, resource (CPU/memory allocations), database, and cache
 * monitoring on this Ktor [Application].
 *
 * @param config monitoring settings controlling exporter, resource tracking, thresholds, and exclusions.
 */
fun Application.configureMonitoring(config: MonitoringConfig = MonitoringConfig()) {
    if (!config.enabled)
        return

    if (pluginOrNull(ResponseSizeRecorder) == null)
        install(ResponseSizeRecorder)

    val inFlightRequests = AtomicInteger(0)

    monitor.subscribe(RoutingRoot.RoutingCallStarted) { routingCall ->
        routingCall.attributes.put(monitoringRouteAttribute, formatRouteTemplate(routingCall.route))
    }

    if (config.measureChunkedRequestBody)
        installRequestBodySizeHook(this)

    registerLifecycleHooks(this, config, inFlightRequests)

    intercept(ApplicationCallPipeline.Monitoring) {
        if (isExcludedPath(call.request.path(), config.excludedPathPrefixes)) {
            proceed()
            return@intercept
        }

        val telemetry = RequestTelemetry()
        call.attributes.put(RequestTelemetryAttribute, telemetry)
        call.request.contentLength()
            ?.let(telemetry::setRequestBytes)

        val trackResources = shouldTrackResources(config.trackCpuAndMemory, config.resourceSampleRate)
        val startedAt = Instant.now()
            .toString()
        val startNanos = System.nanoTime()
        var unhandledError: String? = null
        inFlightRequests.incrementAndGet()

        try {
            withContext(TelemetryCoroutineContextElement(telemetry, trackResources)) {
                proceed()
            }
        } catch (throwable: Throwable) {
            unhandledError = throwable::class.simpleName ?: "Throwable"
            throw throwable
        } finally {
            inFlightRequests.decrementAndGet()
            val durationNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L)
            recordRequestMetric(
                call = call,
                config = config,
                telemetry = telemetry,
                startedAt = startedAt,
                durationNanos = durationNanos,
                trackedResources = trackResources,
                unhandledError = unhandledError
            )
        }
    }
}

/**
 * Mounts the opt-in JSON monitoring endpoints (`/overview`, `/routes`, `/requests`, `/system`) under
 * [path], excluding self-reads from monitoring pollution.
 *
 * Callers should mount these routes inside an authentication block before exposing in production.
 *
 * @param reader [MonitoringReader] backing the monitoring query endpoints.
 * @param path mount path prefix defaulting to `"/v1/monitoring"`.
 */
fun Route.configureMonitoringRoutes(
    reader: MonitoringReader,
    path: String = "/v1/monitoring"
) {
    route(path) {
        install(SkipMonitoringPlugin)
        ControllerBinder.register(this, listOf(MonitoringController(reader)))
    }
}

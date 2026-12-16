package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.ResponseSizeAttribute
import fr.shikkanime.ktor.tracing.impl.NoopSpanExporter
import fr.shikkanime.ktor.tracing.models.SpanKind
import fr.shikkanime.ktor.tracing.models.SpanRecord
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentOptionalParameterRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentTailcardRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RootRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import kotlinx.coroutines.withContext
import java.time.Instant

private const val MILLIS_IN_NANOSECOND = 1_000_000L
private const val UNMATCHED_ROUTE = "UNMATCHED"
private const val DEFAULT_INTERNAL_MAX_ATTRIBUTES = 16
private const val DEFAULT_INTERNAL_MAX_VALUE_LENGTH = 128

internal object SkipTracingPlugin : RouteScopedPlugin<Unit> by createRouteScopedPlugin(
    name = "ShikkanimeSkipTracing",
    body = {
        onCall { call ->
            call.attributes.put(traceSkipAttribute, true)
        }
    }
)

/**
 * Formats the matched Ktor [node] lineage as a low-cardinality route template without raw values
 * or HTTP method/content-type selectors.
 *
 * @param node matched leaf routing node for the current request.
 * @return route template such as `"/v1/animes/{id}"`, or `"/"` at root.
 */
fun formatRouteTemplate(node: RoutingNode): String {
    val segments = generateSequence(node, RoutingNode::parent)
        .toList()
        .asReversed()
        .mapNotNull { current ->
            when (val selector = current.selector) {
                is RootRouteSelector ->
                    selector.toString()
                        .trim('/')
                        .takeIf(String::isNotBlank)

                is PathSegmentConstantRouteSelector -> selector.value
                is PathSegmentParameterRouteSelector ->
                    "${selector.prefix.orEmpty()}{${selector.name}}${selector.suffix.orEmpty()}"

                is PathSegmentOptionalParameterRouteSelector ->
                    "${selector.prefix.orEmpty()}{${selector.name}?}${selector.suffix.orEmpty()}"

                is PathSegmentWildcardRouteSelector -> "*"
                is PathSegmentTailcardRouteSelector ->
                    if (selector.name.isBlank())
                        "{...}"
                    else
                        "${selector.prefix}{${selector.name}...}"

                else -> null
            }
        }
        .filter(String::isNotBlank)

    return if (segments.isEmpty())
        "/"
    else
        "/${segments.joinToString("/")}"
}

/**
 * Checks whether [path] matches any excluded path prefix on segment boundaries.
 *
 * @param path incoming request path without query string.
 * @param prefixes excluded path prefixes configured on [TracingConfig].
 * @return `true` when tracing must be skipped for [path].
 */
private fun isExcludedPath(path: String, prefixes: Set<String>): Boolean =
    prefixes.any { prefix ->
        if (prefix == "/")
            path == "/"
        else
            path == prefix || path.startsWith("$prefix/")
    }

/**
 * Records a completed server span into [TracingConfig.exporter] when tail-sampling accepts it.
 *
 * @param call finished Ktor application call.
 * @param config active tracing configuration.
 * @param traceContext resolved W3C trace context for [call].
 * @param startedAt UTC ISO-8601 instant when request handling started.
 * @param durationMs elapsed request handling duration in milliseconds.
 * @param unhandledError simple class name of any uncaught throwable, or `null`.
 * @return nothing; exports a [SpanRecord] when accepted.
 */
private fun recordServerSpan(
    call: ApplicationCall,
    config: TracingConfig,
    traceContext: TraceContext,
    startedAt: String,
    durationMs: Long,
    unhandledError: String?
) {
    if (config.exporter === NoopSpanExporter || call.attributes.getOrNull(traceSkipAttribute) == true)
        return

    val statusCode = call.response.status()?.value
    val errorType = unhandledError ?: call.attributes.getOrNull(traceErrorAttribute)
    val shouldExport = shouldExportSpan(
        sampled = traceContext.sampled,
        alwaysSampleErrors = config.alwaysSampleErrors,
        slowThresholdMs = config.slowThresholdMs,
        durationMs = durationMs,
        statusCode = statusCode,
        errorType = errorType
    )
    if (!shouldExport)
        return

    val routeTemplate = call.attributes.getOrNull(traceRouteAttribute) ?: UNMATCHED_ROUTE
    // Export the privacy-minimized SERVER span asynchronously after the response is produced
    config.exporter.export(
        SpanRecord(
            traceId = traceContext.traceId,
            spanId = traceContext.spanId,
            parentSpanId = traceContext.parentSpanId,
            service = config.service,
            kind = SpanKind.SERVER,
            name = "${call.request.httpMethod.value} $routeTemplate",
            startedAt = startedAt,
            durationMs = durationMs,
            statusCode = statusCode,
            responseBytes = call.attributes.getOrNull(ResponseSizeAttribute),
            errorType = errorType,
            correlationId = traceContext.correlationId
        )
    )
}

/**
 * Installs W3C distributed tracing on this Ktor [Application].
 *
 * Reads incoming `traceparent` / `tracestate` headers (or creates a root trace when absent or
 * malformed), echoes `traceparent` on the HTTP response, propagates the [TraceContext] across
 * suspending handlers via [TraceContextElement], and exports privacy-minimized [SpanRecord]s to
 * [TracingConfig.exporter] using matched route templates rather than raw URLs.
 *
 * @param config tracing configuration controlling sampling, service identity, exclusions, and sink.
 * @return nothing; installs tracing hooks and monitors on this application.
 */
fun Application.configureTracing(config: TracingConfig = TracingConfig()) {
    if (!config.enabled)
        return

    monitor.subscribe(RoutingRoot.RoutingCallStarted) { routingCall ->
        routingCall.attributes.put(traceRouteAttribute, formatRouteTemplate(routingCall.route))
    }

    if (config.closeExporterOnStop) {
        monitor.subscribe(ApplicationStopped) {
            // Flush and release exporter resources cleanly when the Ktor server shuts down
            config.exporter.close()
        }
    }

    intercept(ApplicationCallPipeline.Monitoring) {
        if (isExcludedPath(call.request.path(), config.excludedPathPrefixes)) {
            proceed()
            return@intercept
        }

        val correlationId = config.correlationIdResolver?.invoke(call)
            ?.takeIf(TraceContext::isValidCorrelationId)
        val traceContext = TraceContext.fromTraceParent(
            header = call.request.headers[TRACEPARENT_HEADER],
            traceState = call.request.headers[TRACESTATE_HEADER],
            correlationId = correlationId,
            defaultSampled = shouldHeadSample(config.sampleRate)
        )

        call.attributes.put(traceContextAttribute, traceContext)
        call.response.headers.append(TRACEPARENT_HEADER, traceContext.toTraceParent())

        val startedAt = Instant.now()
            .toString()
        val startNanos = System.nanoTime()
        var unhandledError: String? = null

        try {
            withContext(TraceContextElement(traceContext)) {
                proceed()
            }
        } catch (throwable: Throwable) {
            unhandledError = throwable::class.simpleName ?: "Throwable"
            throw throwable
        } finally {
            recordServerSpan(
                call = call,
                config = config,
                traceContext = traceContext,
                startedAt = startedAt,
                durationMs = (System.nanoTime() - startNanos) / MILLIS_IN_NANOSECOND,
                unhandledError = unhandledError
            )
        }
    }
}

/**
 * Truncates and bounds custom span [attributes] to protect against unbounded cardinality or large
 * values.
 *
 * @param attributes caller-supplied diagnostic key-value attributes.
 * @param maxAttributes maximum number of attributes to retain.
 * @param maxValueLength maximum character length retained per attribute value.
 * @return bounded map of sanitized attributes.
 */
private fun sanitizeAttributes(
    attributes: Map<String, String>,
    maxAttributes: Int,
    maxValueLength: Int
): Map<String, String> {
    if (attributes.isEmpty() || maxAttributes == 0)
        return emptyMap()

    return attributes.entries
        .take(maxAttributes)
        .associate { (key, value) -> key to value.take(maxValueLength) }
}

/**
 * Executes [block] inside a child [SpanKind.INTERNAL] span linked to [currentTraceContext].
 *
 * Any thrown exception is rethrown after recording only its simple class name as `errorType`.
 *
 * @param name low-cardinality span name describing the operation.
 * @param service emitting service name.
 * @param exporter sink receiving the completed internal span.
 * @param attributes bounded non-PII diagnostic attributes attached to the span.
 * @param maxAttributes maximum number of attributes retained.
 * @param maxAttributeValueLength maximum character length retained per attribute value.
 * @param block suspending operation to measure.
 * @return the result returned by [block].
 */
suspend fun <T> withSpan(
    name: String,
    service: String = resolveDefaultService(),
    exporter: SpanExporter = NoopSpanExporter,
    attributes: Map<String, String> = emptyMap(),
    maxAttributes: Int = DEFAULT_INTERNAL_MAX_ATTRIBUTES,
    maxAttributeValueLength: Int = DEFAULT_INTERNAL_MAX_VALUE_LENGTH,
    block: suspend () -> T
): T {
    val parent = currentTraceContext()
    val child = parent?.newChildSpan() ?: TraceContext.createRoot()
    val startedAt = Instant.now()
        .toString()
    val startNanos = System.nanoTime()
    var errorType: String? = null

    try {
        return withTraceContext(child) {
            block()
        }
    } catch (throwable: Throwable) {
        errorType = throwable::class.simpleName ?: "Throwable"
        throw throwable
    } finally {
        if (exporter !== NoopSpanExporter && (child.sampled || errorType != null)) {
            val durationMs = (System.nanoTime() - startNanos) / MILLIS_IN_NANOSECOND
            val sanitizedAttributes = sanitizeAttributes(
                attributes = attributes,
                maxAttributes = maxAttributes,
                maxValueLength = maxAttributeValueLength
            )
            // Export the completed internal child span linked to the active trace
            exporter.export(
                SpanRecord(
                    traceId = child.traceId,
                    spanId = child.spanId,
                    parentSpanId = child.parentSpanId,
                    service = service,
                    kind = SpanKind.INTERNAL,
                    name = name,
                    startedAt = startedAt,
                    durationMs = durationMs,
                    errorType = errorType,
                    correlationId = child.correlationId,
                    attributes = sanitizedAttributes
                )
            )
        }
    }
}

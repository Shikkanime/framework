package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.ResponseSizeAttribute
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
import java.util.concurrent.ThreadLocalRandom

private const val MILLIS_IN_NANOSECOND = 1_000_000L
private const val HTTP_SERVER_ERROR_THRESHOLD = 500
private const val UNMATCHED_ROUTE = "UNMATCHED"

internal val SkipTracingPlugin: RouteScopedPlugin<Unit> =
    createRouteScopedPlugin("ShikkanimeSkipTracing") {
        onCall { call ->
            call.attributes.put(TraceSkipAttribute, true)
        }
    }

/**
 * Mounts W3C distributed tracing on this Ktor [Application].
 *
 * Reads incoming `traceparent` / `tracestate` headers (or creates a root trace when absent or
 * malformed), echoes `traceparent` on the HTTP response, propagates the [TraceContext] across
 * suspending handlers via [TraceContextElement], and exports privacy-minimized [SpanRecord]s to
 * [TracingConfig.exporter] using matched route templates rather than raw URLs.
 *
 * @param config tracing configuration controlling sampling, service identity, exclusions, and sink.
 */
fun Application.configureTracing(config: TracingConfig = TracingConfig()) {
    if (!config.enabled)
        return

    monitor.subscribe(RoutingRoot.RoutingCallStarted) { routingCall ->
        routingCall.attributes.put(TraceRouteAttribute, formatRouteTemplate(routingCall.route))
    }

    if (config.closeExporterOnStop) {
        monitor.subscribe(ApplicationStopped) {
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

        call.attributes.put(TraceContextAttribute, traceContext)
        call.response.headers.append(TRACEPARENT_HEADER, traceContext.toTraceParent())

        val startedAt = Instant.now().toString()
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
    val startedAt = Instant.now().toString()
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

private const val DEFAULT_INTERNAL_MAX_ATTRIBUTES = 16
private const val DEFAULT_INTERNAL_MAX_VALUE_LENGTH = 128

private fun recordServerSpan(
    call: ApplicationCall,
    config: TracingConfig,
    traceContext: TraceContext,
    startedAt: String,
    durationMs: Long,
    unhandledError: String?
) {
    if (config.exporter === NoopSpanExporter)
        return
    if (call.attributes.getOrNull(TraceSkipAttribute) == true)
        return

    val statusCode = call.response.status()?.value
    val errorType = unhandledError ?: call.attributes.getOrNull(TraceErrorAttribute)
    if (
        !shouldExportSpan(
            sampled = traceContext.sampled,
            alwaysSampleErrors = config.alwaysSampleErrors,
            slowThresholdMs = config.slowThresholdMs,
            durationMs = durationMs,
            statusCode = statusCode,
            errorType = errorType
        )
    ) {
        return
    }

    val routeTemplate = call.attributes.getOrNull(TraceRouteAttribute) ?: UNMATCHED_ROUTE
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

internal fun shouldExportSpan(
    sampled: Boolean,
    alwaysSampleErrors: Boolean,
    slowThresholdMs: Long?,
    durationMs: Long,
    statusCode: Int?,
    errorType: String?
): Boolean {
    if (sampled)
        return true
    if (alwaysSampleErrors && (errorType != null || (statusCode != null && statusCode >= HTTP_SERVER_ERROR_THRESHOLD)))
        return true
    if (slowThresholdMs != null && durationMs >= slowThresholdMs)
        return true

    return false
}

internal fun formatRouteTemplate(node: RoutingNode): String {
    val segments = generateSequence(node) { it.parent }
        .toList()
        .asReversed()
        .mapNotNull { current ->
            when (val selector = current.selector) {
                is RootRouteSelector -> selector.toString().trim('/').takeIf(String::isNotBlank)
                is PathSegmentConstantRouteSelector -> selector.value
                is PathSegmentParameterRouteSelector ->
                    "${selector.prefix.orEmpty()}{${selector.name}}${selector.suffix.orEmpty()}"

                is PathSegmentOptionalParameterRouteSelector ->
                    "${selector.prefix.orEmpty()}{${selector.name}?}${selector.suffix.orEmpty()}"

                is PathSegmentWildcardRouteSelector -> "*"
                is PathSegmentTailcardRouteSelector ->
                    if (selector.name.isBlank()) "{...}" else "${selector.prefix.orEmpty()}{${selector.name}...}"

                else -> null
            }
        }
        .filter(String::isNotBlank)

    return if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
}

private fun isExcludedPath(path: String, prefixes: Set<String>): Boolean =
    prefixes.any { prefix ->
        if (prefix == "/")
            path == "/"
        else
            path == prefix || path.startsWith("$prefix/")
    }

private fun shouldHeadSample(sampleRate: Double): Boolean =
    when {
        sampleRate >= 1.0 -> true
        sampleRate <= 0.0 -> false
        else -> ThreadLocalRandom.current().nextDouble() < sampleRate
    }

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

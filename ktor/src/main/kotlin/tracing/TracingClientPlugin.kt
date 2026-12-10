package fr.shikkanime.ktor.tracing

import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import java.time.Instant

private const val MILLIS_IN_NANOSECOND = 1_000_000L
private const val DEFAULT_SLOW_THRESHOLD_MS = 1_000L

/**
 * Configuration DSL for [TracingClient].
 *
 * @property service emitting service name recorded on outgoing client spans.
 * @property exporter non-blocking sink receiving completed client spans.
 * @property alwaysSampleErrors forces export when an outgoing call fails or returns HTTP 5xx.
 * @property slowThresholdMs forces export when an outgoing call exceeds this duration in ms.
 */
class TracingClientConfig {
    var service: String = resolveDefaultService()
    var exporter: SpanExporter = NoopSpanExporter
    var alwaysSampleErrors: Boolean = true
    var slowThresholdMs: Long? = DEFAULT_SLOW_THRESHOLD_MS
}

/**
 * Ktor HTTP client plugin propagating W3C `traceparent` / `tracestate` headers from the active
 * [TraceContextElement] and optionally exporting [SpanKind.CLIENT] spans.
 *
 * Outgoing span names record only `<METHOD> <host>` so URL path parameters and query strings are
 * never stored.
 */
val TracingClient: ClientPlugin<TracingClientConfig> =
    createClientPlugin("ShikkanimeTracingClient", ::TracingClientConfig) {
        val service = pluginConfig.service
        val exporter = pluginConfig.exporter
        val alwaysSampleErrors = pluginConfig.alwaysSampleErrors
        val slowThresholdMs = pluginConfig.slowThresholdMs

        require(isValidServiceName(service)) { "service must match [A-Za-z0-9._-]{1,64}" }
        require(slowThresholdMs == null || slowThresholdMs >= 0L) {
            "slowThresholdMs must be non-negative"
        }

        on(Send) { request ->
            val parent = currentTraceContext()
            val spanContext = parent?.newChildSpan() ?: TraceContext.createRoot()

            if (!request.headers.contains(TRACEPARENT_HEADER))
                request.headers.append(TRACEPARENT_HEADER, spanContext.toTraceParent())

            val traceState = parent?.traceState
            if (traceState != null && !request.headers.contains(TRACESTATE_HEADER))
                request.headers.append(TRACESTATE_HEADER, traceState)

            val startedAt = Instant.now().toString()
            val startNanos = System.nanoTime()
            var statusCode: Int? = null
            var errorType: String? = null

            try {
                val clientCall = proceed(request)
                statusCode = clientCall.response.status.value
                clientCall
            } catch (throwable: Throwable) {
                errorType = throwable::class.simpleName ?: "Throwable"
                throw throwable
            } finally {
                if (exporter !== NoopSpanExporter) {
                    val durationMs = (System.nanoTime() - startNanos) / MILLIS_IN_NANOSECOND
                    if (
                        shouldExportSpan(
                            sampled = spanContext.sampled,
                            alwaysSampleErrors = alwaysSampleErrors,
                            slowThresholdMs = slowThresholdMs,
                            durationMs = durationMs,
                            statusCode = statusCode,
                            errorType = errorType
                        )
                    ) {
                        exporter.export(
                            SpanRecord(
                                traceId = spanContext.traceId,
                                spanId = spanContext.spanId,
                                parentSpanId = spanContext.parentSpanId,
                                service = service,
                                kind = SpanKind.CLIENT,
                                name = "${request.method.value} ${request.url.host}",
                                startedAt = startedAt,
                                durationMs = durationMs,
                                statusCode = statusCode,
                                errorType = errorType,
                                correlationId = spanContext.correlationId
                            )
                        )
                    }
                }
            }
        }
    }

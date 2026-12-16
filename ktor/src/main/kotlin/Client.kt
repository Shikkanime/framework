package fr.shikkanime.ktor

import fr.shikkanime.ktor.tracing.SpanExporter
import fr.shikkanime.ktor.tracing.TracingClient
import fr.shikkanime.ktor.tracing.impl.NoopSpanExporter
import fr.shikkanime.ktor.tracing.models.SpanKind
import fr.shikkanime.ktor.tracing.resolveDefaultService
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.serialization.kotlinx.protobuf.*
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * Creates a preconfigured [HttpClient] using the OkHttp engine.
 *
 * Configures HTTP timeouts (30s request, 10s connect, 30s socket), registers content negotiation
 * for JSON, Protobuf, and CBOR using [defaultJson], [defaultProtoBuf], and [defaultCbor], and
 * installs [TracingClient] so W3C `traceparent`/`tracestate` headers propagate automatically from
 * the active coroutine context.
 *
 * @param service logical service name recorded when [exporter] captures outgoing client spans.
 * @param exporter optional [SpanExporter] recording outgoing [SpanKind.CLIENT] spans.
 * @return a new preconfigured [HttpClient] instance.
 */
@OptIn(ExperimentalSerializationApi::class)
fun createHttpClient(
    service: String = resolveDefaultService(),
    exporter: SpanExporter = NoopSpanExporter
): HttpClient =
    HttpClient(OkHttp) {
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 30_000
        }

        install(ContentNegotiation) {
            json(defaultJson)
            protobuf(defaultProtoBuf)
            cbor(defaultCbor)
        }

        install(TracingClient) {
            this.service = service
            this.exporter = exporter
        }
    }
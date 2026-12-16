package fr.shikkanime.ktor

import fr.shikkanime.ktor.tracing.SkipTracingPlugin
import fr.shikkanime.ktor.tracing.SpanExporter
import fr.shikkanime.ktor.tracing.SpanReader
import fr.shikkanime.ktor.tracing.TRACEPARENT_HEADER
import fr.shikkanime.ktor.tracing.TRACESTATE_HEADER
import fr.shikkanime.ktor.tracing.TracingConfig
import fr.shikkanime.ktor.tracing.configureTracing
import fr.shikkanime.ktor.tracing.controllers.TracingController
import fr.shikkanime.ktor.tracing.impl.NoopSpanExporter
import io.ktor.http.*
import io.ktor.openapi.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.serialization.kotlinx.protobuf.*
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule

/**
 * Configures the default content negotiation, response compression, CORS, and W3C distributed
 * tracing modules, and registers the built-in [HealthController].
 *
 * Content negotiation supports JSON, Protobuf, and CBOR formats using standard framework
 * configurations; responses above 256 bytes are gzip-compressed when the client accepts it. CORS
 * accepts requests from any host using Ktor's default HTTP methods and exposes W3C tracing headers
 * when enabled. W3C `traceparent` propagation is active by default with zero I/O unless a
 * [SpanExporter] is configured on [tracing]. A `GET /health` route returning `OK` is bound
 * automatically so every consumer exposes the same UP endpoint.
 *
 * @param extraModules kotlinx serialization modules merged into the JSON converter.
 * @param tracing distributed tracing configuration (defaults to propagation-only [NoopSpanExporter]).
 */
fun Application.configureDefaultModules(
    vararg extraModules: SerializersModule = emptyArray(),
    tracing: TracingConfig = TracingConfig()
) {
    configureTracing(tracing)
    if (pluginOrNull(ResponseSizeRecorder) == null)
        install(ResponseSizeRecorder)
    configureContentNegotiation(*extraModules)
    configureCompression()
    configureCORS(tracing)
    routing {
        ControllerBinder.register(this, listOf(HealthController()))
    }
}

/**
 * Compresses responses with gzip, falling back to deflate.
 *
 * The browser negotiates the encoding with `Accept-Encoding` and decompresses transparently, so a
 * JSON, Protobuf or CBOR payload costs less on the wire without changing a DTO. Binary payloads
 * (images, archives) are left untouched by Ktor's content type conditions.
 */
private fun Application.configureCompression() {
    install(Compression) {
        // An administration page is already worth compressing below the 1 KiB default.
        minimumSize(256)
        gzip()
        deflate()
    }
}

/**
 * Builds the JSON converter of the content negotiation, with [extraModules] merged in.
 *
 * @param extraModules kotlinx serialization modules, one per wire type the framework cannot
 * annotate itself (the GraphQL request types, for example).
 * @return the JSON format every JSON route serializes with.
 */
private fun buildJsonConverter(extraModules: Array<out SerializersModule>): Json =
    if (extraModules.isEmpty())
        defaultJson
    else
        Json(defaultJson) {
            serializersModule = extraModules.fold(defaultJson.serializersModule) { acc, module ->
                SerializersModule {
                    include(acc)
                    include(module)
                }
            }
        }

/**
 * Configures Content Negotiation on the server using [defaultJson], [defaultProtoBuf], and [defaultCbor].
 *
 * @param extraModules kotlinx serialization modules merged into the JSON converter, one per wire
 * type the framework cannot annotate itself (the GraphQL request types, for example).
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun Application.configureContentNegotiation(vararg extraModules: SerializersModule = emptyArray()) {
    install(ContentNegotiation) {
        // Both registrations are needed, and testing removed each one to prove it:
        // - Application.Json answers the Accept-based response negotiation (a lone Any answers
        //   406 Not Acceptable instead);
        // - Any parses a request body sent as text/plain, octet-stream, or with no Content-Type,
        //   which is how GraphQL clients and .http files post their query.
        json(buildJsonConverter(extraModules))
        json(buildJsonConverter(extraModules), ContentType.Any)
        protobuf(defaultProtoBuf)
        cbor(defaultCbor)
    }
}

/**
 * Configures CORS on the server to accept requests from any host using default HTTP methods and
 * allows/exposes W3C tracing headers when [tracing] permits it.
 *
 * @param tracing tracing configuration governing whether `traceparent` and `tracestate` headers are
 * permitted and exposed.
 */
internal fun Application.configureCORS(tracing: TracingConfig = TracingConfig()) {
    install(CORS) {
        anyHost()
        HttpMethod.DefaultMethods.forEach(::allowMethod)
        if (tracing.enabled && tracing.exposeCorsHeaders) {
            allowHeader(TRACEPARENT_HEADER)
            allowHeader(TRACESTATE_HEADER)
            exposeHeader(TRACEPARENT_HEADER)
        }
    }
}

/**
 * Adds a Swagger UI endpoint at `/swagger` for the routes registered under this route.
 *
 * @param title title displayed in the generated OpenAPI documentation.
 * @param version API version displayed in the generated OpenAPI documentation.
 */
fun Route.configureSwaggerRoute(title: String, version: String) {
    swaggerUI("/swagger") {
        info = OpenApiInfo(title, version)
        source = OpenApiDocSource.Routing(ContentType.Application.Json) {
            routingRoot.descendants()
        }
    }
}

/**
 * Mounts the distributed tracing read API (`GET <path>` and `GET <path>/{traceId}`) under this
 * route, excluding self-reads from span recording.
 *
 * Like [configureSwaggerRoute], this route is opt-in so applications decide where and behind which
 * authentication block it is exposed.
 *
 * @param reader span store queried by the endpoints.
 * @param path base mount path relative to this [Route] (defaults to `"/v1/traces"`).
 */
fun Route.configureTracingRoutes(
    reader: SpanReader,
    path: String = "/v1/traces"
) {
    route(path) {
        install(SkipTracingPlugin)
        ControllerBinder.register(this, listOf(TracingController(reader)))
    }
}
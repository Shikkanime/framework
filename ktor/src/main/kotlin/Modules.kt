package fr.shikkanime.ktor

import io.ktor.http.*
import io.ktor.openapi.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.serialization.kotlinx.protobuf.*
import io.ktor.server.application.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule

/**
 * Configures the default forwarded headers, content negotiation, response compression and CORS
 * modules, and registers the built-in [HealthController].
 *
 * `Forwarded` and `X-Forwarded-*` headers are honoured so reverse-proxy TLS termination (e.g.
 * Caddy or Nginx) preserves the external scheme, host, port, and client address. Content
 * negotiation supports JSON, Protobuf, and CBOR formats using standard framework configurations;
 * responses above 256 bytes are gzip-compressed when the client accepts it. CORS accepts requests
 * from any host using Ktor's default HTTP methods, non-simple `Content-Type` values (such as
 * `application/json`), and `Authorization` headers. A `GET /health` route returning `OK` is bound
 * automatically so every consumer exposes the same UP endpoint.
 *
 * @param extraModules additional kotlinx serialization modules merged into JSON negotiation.
 */
fun Application.configureDefaultModules(vararg extraModules: SerializersModule = emptyArray()) {
    install(ResponseSizeRecorder)
    configureForwardedHeaders()
    configureContentNegotiation(*extraModules)
    configureCompression()
    configureCORS()
    routing {
        ControllerBinder.register(this, listOf(HealthController()))
    }
}

/**
 * Honours standard `Forwarded` and reverse-proxy `X-Forwarded-*` headers so requests terminated
 * in TLS by a reverse proxy (such as Caddy or Nginx) preserve their external scheme, host, port,
 * and client address.
 */
private fun Application.configureForwardedHeaders() {
    install(ForwardedHeaders)
    install(XForwardedHeaders)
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
 * Configures CORS on the server to accept requests from any host using default HTTP methods,
 * non-simple `Content-Type` values (such as `application/json`), and `Authorization` headers.
 */
internal fun Application.configureCORS() {
    install(CORS) {
        anyHost()
        HttpMethod.DefaultMethods.forEach(::allowMethod)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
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
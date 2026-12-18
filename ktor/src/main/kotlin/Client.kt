package fr.shikkanime.ktor

import fr.shikkanime.ktor.security.client.ClientAuth
import fr.shikkanime.ktor.security.client.ClientAuthPlugin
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
 * optionally installs [ClientAuthPlugin] when [auth] is provided.
 *
 * @param auth optional outgoing authentication strategy ([ClientAuth.ApiKey],
 * [ClientAuth.StaticBearer], or [ClientAuth.BearerRefresh]).
 * @return a new preconfigured [HttpClient] instance.
 */
@OptIn(ExperimentalSerializationApi::class)
fun createHttpClient(auth: ClientAuth? = null): HttpClient =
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

        if (auth != null) {
            install(ClientAuthPlugin) {
                this.auth = auth
            }
        }
    }
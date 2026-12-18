package fr.shikkanime.ktor.security.client

import fr.shikkanime.ktor.security.TokenPair
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Configuration holder for [ClientAuthPlugin].
 *
 * @property auth outgoing authentication strategy applied to client requests.
 */
class ClientAuthPluginConfig {
    var auth: ClientAuth? = null
}

// Ktor client plugin applying [ClientAuth] credentials and single-flight Bearer refresh on 401.
// Caller-supplied headers take precedence; BearerRefresh serializes 401 refreshes on a mutex.
val ClientAuthPlugin: ClientPlugin<ClientAuthPluginConfig> =
    createClientPlugin("ShikkanimeClientAuth", ::ClientAuthPluginConfig) {
        val auth = pluginConfig.auth ?: return@createClientPlugin
        val refreshMutex = Mutex()

        on(Send) { request ->
            when (auth) {
                is ClientAuth.ApiKey -> {
                    if (!request.headers.contains(auth.headerName))
                        request.header(auth.headerName, "${auth.prefix.orEmpty()}${auth.key}")
                    proceed(request)
                }

                is ClientAuth.StaticBearer -> {
                    if (!request.headers.contains(HttpHeaders.Authorization))
                        request.header(HttpHeaders.Authorization, "Bearer ${auth.token}")
                    proceed(request)
                }

                is ClientAuth.BearerRefresh ->
                    executeWithBearerRefresh(auth, refreshMutex, request)
            }
        }
    }

/**
 * Executes [request] with the stored Bearer access token and refreshes once on HTTP 401.
 *
 * @param auth Bearer refresh strategy holding token storage and refresh callback.
 * @param refreshMutex single-flight mutex serializing concurrent refresh calls.
 * @param request outgoing HTTP request builder.
 * @return the original or single-replayed [HttpClientCall].
 */
private suspend fun Send.Sender.executeWithBearerRefresh(
    auth: ClientAuth.BearerRefresh,
    refreshMutex: Mutex,
    request: HttpRequestBuilder
): HttpClientCall {
    if (request.headers.contains(HttpHeaders.Authorization))
        return proceed(request)

    val initialPair = auth.tokenStorage.current()
    if (initialPair != null)
        request.header(HttpHeaders.Authorization, "Bearer ${initialPair.accessToken}")

    val initialCall = proceed(request)
    if (initialCall.response.status != HttpStatusCode.Unauthorized)
        return initialCall

    val freshAccessToken = resolveRefreshedToken(auth, refreshMutex, initialPair)
        ?: return initialCall

    request.headers.remove(HttpHeaders.Authorization)
    request.header(HttpHeaders.Authorization, "Bearer $freshAccessToken")
    return proceed(request)
}

/**
 * Acquires [refreshMutex] and rotates tokens unless another coroutine already refreshed them.
 *
 * @param auth Bearer refresh strategy holding token storage and refresh callback.
 * @param refreshMutex single-flight mutex serializing concurrent refresh calls.
 * @param initialPair token pair observed when the failed request was sent.
 * @return fresh access token, or `null` if no refresh token exists or rotation failed.
 */
private suspend fun resolveRefreshedToken(
    auth: ClientAuth.BearerRefresh,
    refreshMutex: Mutex,
    initialPair: TokenPair?
): String? =
    refreshMutex.withLock {
        val latest = auth.tokenStorage.current()
        if (latest != null && latest.accessToken != initialPair?.accessToken)
            return@withLock latest.accessToken

        val refreshToken = latest?.refreshToken ?: return@withLock null
        val refreshed = runCatching { auth.refreshTokens(refreshToken) }
            .getOrNull()
        if (refreshed == null) {
            auth.tokenStorage.clear()
            return@withLock null
        }

        auth.tokenStorage.update(refreshed)
        refreshed.accessToken
    }

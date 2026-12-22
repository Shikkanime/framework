package fr.shikkanime.ktor.security.client

import fr.shikkanime.ktor.security.TokenPair
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe persistence contract for client-side JWT access and refresh token pairs.
 */
interface ClientTokenStorage {
    /**
     * Returns the currently stored token pair, or `null` when unauthenticated.
     *
     * @return current [TokenPair], or `null`.
     */
    @Suppress("KDoc") suspend fun current(): TokenPair?

    /**
     * Persists a newly obtained or rotated [pair].
     *
     * @param pair fresh token pair to store.
     */
    suspend fun update(pair: TokenPair)

    /**
     * Removes any stored tokens, typically after refresh failure or logout.
     */
    suspend fun clear()
}

/**
 * In-memory [ClientTokenStorage] backed by an [AtomicReference].
 *
 * @param initial optional initial [TokenPair] available immediately after construction.
 */
class InMemoryClientTokenStorage(
    initial: TokenPair? = null
) : ClientTokenStorage {
    private val ref = AtomicReference(initial)

    override suspend fun current(): TokenPair? =
        ref.get()

    override suspend fun update(pair: TokenPair) {
        ref.set(pair)
    }

    override suspend fun clear() {
        ref.set(null)
    }
}

/**
 * Outgoing HTTP authentication strategy consumed by `createHttpClient` and [ClientAuthPlugin].
 */
sealed interface ClientAuth {
    /**
     * Attaches an API key header on every outgoing request unless already set by the caller.
     *
     * @property key raw secret key sent in [headerName].
     * @property headerName HTTP header name (defaults to `"X-API-Key"`).
     * @property prefix optional prefix prepended before [key] (for example `"ApiKey "`).
     */
    data class ApiKey(
        val key: String,
        val headerName: String = "X-API-Key",
        val prefix: String? = null
    ) : ClientAuth {
        init {
            require(key.isNotBlank()) { "API key cannot be blank" }
            require(headerName.isNotBlank()) { "Header name cannot be blank" }
        }
    }

    /**
     * Attaches a static `Authorization: Bearer <token>` header unless already set by the caller.
     *
     * @property token raw bearer token sent on outgoing requests.
     */
    data class StaticBearer(
        val token: String
    ) : ClientAuth {
        init {
            require(token.isNotBlank()) { "Bearer token cannot be blank" }
        }
    }

    /**
     * Attaches the current Bearer access token from [tokenStorage] and automatically refreshes
     * once on HTTP 401 using single-flight locking before replaying the failed request.
     *
     * @property tokenStorage mutable holder supplying the active access and refresh tokens.
     * @property refreshTokens suspend callback exchanging a refresh token for a new [TokenPair],
     * or returning `null` when rotation fails.
     */
    class BearerRefresh(
        val tokenStorage: ClientTokenStorage,
        val refreshTokens: suspend (refreshToken: String) -> TokenPair?
    ) : ClientAuth
}

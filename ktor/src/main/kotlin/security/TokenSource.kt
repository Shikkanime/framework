package fr.shikkanime.ktor.security

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall

/**
 * Extracts a raw bearer or session token from an incoming [ApplicationCall].
 */
fun interface TokenExtractor {
    /**
     * Reads a raw token from [call], or returns `null` when no token is present.
     *
     * @param call incoming HTTP call.
     * @return the extracted raw token, or `null` when absent.
     */
    fun extract(call: ApplicationCall): String?
}

/**
 * Built-in [TokenExtractor] factories for common HTTP token transport strategies.
 */
object TokenSources {
    private const val BEARER_SCHEME_LENGTH = 7

    /**
     * Extracts a token from an `Authorization: Bearer <token>` header (case-insensitive scheme).
     *
     * @param headerName HTTP header carrying the Bearer credential.
     * @return a [TokenExtractor] reading the Bearer token.
     */
    fun bearer(headerName: String = HttpHeaders.Authorization): TokenExtractor =
        TokenExtractor { call ->
            val raw = call.request.headers[headerName]?.trim() ?: return@TokenExtractor null
            if (!raw.startsWith("bearer ", ignoreCase = true))
                return@TokenExtractor null
            val token = raw.substring(BEARER_SCHEME_LENGTH)
                .trim()
            token.takeIf { it.isNotEmpty() && !it.contains(' ') }
        }

    /**
     * Extracts a token from a named HTTP cookie.
     *
     * @param cookieName name of the cookie holding the token.
     * @return a [TokenExtractor] reading the cookie value.
     */
    fun cookie(cookieName: String): TokenExtractor {
        require(cookieName.isNotBlank()) { "Cookie name cannot be blank" }
        return TokenExtractor { call ->
            call.request.cookies[cookieName]?.takeIf(String::isNotBlank)
        }
    }

    /**
     * Extracts a token from a Bearer header first, falling back to [cookieName] when absent.
     *
     * @param cookieName fallback cookie name when the header is missing.
     * @param headerName HTTP header checked first for a Bearer token.
     * @return a composite [TokenExtractor].
     */
    fun bearerOrCookie(
        cookieName: String,
        headerName: String = HttpHeaders.Authorization
    ): TokenExtractor {
        val headerExtractor = bearer(headerName)
        val cookieExtractor = cookie(cookieName)
        return TokenExtractor { call ->
            headerExtractor.extract(call) ?: cookieExtractor.extract(call)
        }
    }

    /**
     * Extracts a raw token directly from [headerName] without a scheme prefix.
     *
     * @param headerName HTTP header holding the raw token.
     * @return a [TokenExtractor] reading the header value.
     */
    fun header(headerName: String): TokenExtractor {
        require(headerName.isNotBlank()) { "Header name cannot be blank" }
        return TokenExtractor { call ->
            call.request.headers[headerName]
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        }
    }
}

package fr.shikkanime.ktor.security

import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.AuthenticationContext
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.AuthenticationProvider
import java.security.MessageDigest

// Default provider name used by `jwt { ... }` when no explicit name is given.
const val DEFAULT_JWT_PROVIDER: String = "jwt"

// Default provider name used by `apiKey { ... }` when no explicit name is given.
const val DEFAULT_API_KEY_PROVIDER: String = "api-key"

private const val DEFAULT_CHALLENGE_KEY = "shikkanime-auth"

internal interface RegisteredSecurityProvider {
    val name: String

    /**
     * Registers this provider into Ktor's [authConfig].
     *
     * @param authConfig Ktor authentication configuration receiving the provider.
     * @param defaultOnUnauthorized fallback HTTP 401 handler when the provider has no override.
     */
    fun register(
        authConfig: AuthenticationConfig,
        defaultOnUnauthorized: suspend (ApplicationCall) -> Unit
    )
}

internal class DelegatingAuthProvider(
    config: Config
) : AuthenticationProvider(config) {
    class Config(
        name: String,
        val extractCredentials: (ApplicationCall) -> Any?,
        val authenticateCredentials: suspend (ApplicationCall, Any) -> AuthPrincipal?,
        val onUnauthorized: suspend (ApplicationCall) -> Unit
    ) : AuthenticationProvider.Config(name)

    private val extractCredentials: (ApplicationCall) -> Any? = config.extractCredentials
    private val authenticateCredentials: suspend (ApplicationCall, Any) -> AuthPrincipal? =
        config.authenticateCredentials
    private val onUnauthorized: suspend (ApplicationCall) -> Unit = config.onUnauthorized

    override suspend fun onAuthenticate(context: AuthenticationContext) {
        val call = context.call
        val raw = extractCredentials(call)
        if (raw == null) {
            challengeWith(context, AuthenticationFailedCause.NoCredentials)
            return
        }

        val principal = runCatching { authenticateCredentials(call, raw) }
            .getOrNull()
        if (principal != null) {
            context.principal(principal)
            return
        }

        challengeWith(context, AuthenticationFailedCause.InvalidCredentials)
    }

    /**
     * Attaches an unauthorized challenge for [cause] to [context].
     *
     * @param context Ktor authentication context being evaluated.
     * @param cause reason credentials failed or were absent.
     */
    private fun challengeWith(
        context: AuthenticationContext,
        cause: AuthenticationFailedCause
    ) {
        val key = name ?: DEFAULT_CHALLENGE_KEY
        context.challenge(key, cause) { challenge, failedCall ->
            onUnauthorized(failedCall)
            challenge.complete()
        }
    }
}

/**
 * Configuration DSL for a JWT authentication provider registered via `jwt(...)`.
 *
 * @property name unique provider identifier referenced by `@Secured(providers = [...])`.
 * @property tokenService token issuance/verification service backing this provider (required).
 * @property tokenExtractor strategy extracting the raw JWT from incoming requests (defaults to Bearer).
 * @property validate optional hook called after signature and claim verification; return `null`
 * to reject the token or return a custom [AuthPrincipal] subtype.
 * @property onUnauthorized optional provider-specific HTTP 401 handler overriding the global handler.
 */
class JwtProviderConfig(
    val name: String
) {
    var tokenService: JwtTokenService? = null
    var tokenExtractor: TokenExtractor = TokenSources.bearer()
    var validate: (suspend (VerifiedJwt) -> AuthPrincipal?)? = null
    var onUnauthorized: (suspend (ApplicationCall) -> Unit)? = null

    /**
     * Validates this configuration and builds a [RegisteredSecurityProvider].
     *
     * @return the configured JWT [RegisteredSecurityProvider].
     */
    internal fun build(): RegisteredSecurityProvider {
        val service = requireNotNull(tokenService) {
            "JWT provider '$name' requires a non-null tokenService"
        }
        val extractor = tokenExtractor
        val customValidator = validate
        val providerUnauthorized = onUnauthorized

        return object : RegisteredSecurityProvider {
            override val name: String = this@JwtProviderConfig.name

            override fun register(
                authConfig: AuthenticationConfig,
                defaultOnUnauthorized: suspend (ApplicationCall) -> Unit
            ) {
                val config = DelegatingAuthProvider.Config(
                    name = name,
                    extractCredentials = extractor::extract,
                    authenticateCredentials = { _, raw ->
                        val verified = service.verifyAccessToken(raw as String)
                            ?: return@Config null
                        if (customValidator != null)
                            customValidator.invoke(verified)
                        else
                            verified.toDefaultPrincipal(name)
                    },
                    onUnauthorized = providerUnauthorized ?: defaultOnUnauthorized
                )
                authConfig.register(DelegatingAuthProvider(config))
            }
        }
    }
}

/**
 * Configuration DSL for an API key authentication provider registered via `apiKey(...)`.
 *
 * Static keys are stored as SHA-256 digests and verified in constant time across all entries to
 * avoid timing or length side-channels.
 *
 * @property name unique provider identifier referenced by `@Secured(providers = [...])`.
 * @property headerName request header carrying the API key (defaults to `"X-API-Key"`).
 * @property prefix optional expected prefix before the raw key (for example `"Key "`).
 * @property onUnauthorized optional provider-specific HTTP 401 handler overriding the global handler.
 */
class ApiKeyProviderConfig(
    val name: String
) {
    private class HashedKeyEntry(
        val digest: ByteArray,
        val principal: AuthPrincipal
    )

    private val staticEntries = mutableListOf<HashedKeyEntry>()
    private var customValidator: (suspend (String) -> AuthPrincipal?)? = null

    var headerName: String = "X-API-Key"
    var prefix: String? = null
    var onUnauthorized: (suspend (ApplicationCall) -> Unit)? = null

    /**
     * Registers a static API key mapped to a [DefaultAuthPrincipal].
     *
     * @param key raw secret key expected from callers (must not be blank).
     * @param subject logical subject identifier attributed to authenticated calls.
     * @param roles roles granted to callers presenting this key.
     * @param scopes permission scopes granted to callers presenting this key.
     * @param attributes additional metadata attached to the principal.
     */
    fun staticKey(
        key: String,
        subject: String,
        roles: Set<String> = emptySet(),
        scopes: Set<String> = emptySet(),
        attributes: Map<String, Any?> = emptyMap()
    ) {
        require(key.isNotBlank()) { "API key cannot be blank" }
        require(subject.isNotBlank()) { "API key subject cannot be blank" }

        staticEntries.add(
            HashedKeyEntry(
                digest = sha256(key),
                principal = DefaultAuthPrincipal(
                    subject = subject,
                    roles = roles,
                    scopes = scopes,
                    provider = name,
                    attributes = attributes
                )
            )
        )
    }

    /**
     * Registers multiple static API keys mapped to caller-supplied [AuthPrincipal] instances.
     *
     * @param entries mapping of raw secret keys to their corresponding principals.
     */
    fun staticKeys(entries: Map<String, AuthPrincipal>) {
        entries.forEach { (key, principal) ->
            require(key.isNotBlank()) { "API key cannot be blank" }
            staticEntries.add(HashedKeyEntry(sha256(key), principal))
        }
    }

    /**
     * Configures a dynamic validator invoked with the extracted API key.
     *
     * @param validator suspend callback returning an [AuthPrincipal] when valid, or `null`.
     */
    fun validate(validator: suspend (String) -> AuthPrincipal?) {
        customValidator = validator
    }

    /**
     * Validates this configuration and builds a [RegisteredSecurityProvider].
     *
     * @return the configured API key [RegisteredSecurityProvider].
     */
    internal fun build(): RegisteredSecurityProvider {
        require(headerName.isNotBlank()) { "API key headerName cannot be blank" }
        require(staticEntries.isNotEmpty() || customValidator != null) {
            "API key provider '$name' requires staticKey/staticKeys or validate { ... }"
        }
        require(!(staticEntries.isNotEmpty() && customValidator != null)) {
            "API key provider '$name' cannot combine static keys with a custom validate callback"
        }

        val snapshot = staticEntries.toList()
        val validator = customValidator
        val configuredHeader = headerName
        val configuredPrefix = prefix
        val providerUnauthorized = onUnauthorized

        return object : RegisteredSecurityProvider {
            override val name: String = this@ApiKeyProviderConfig.name

            override fun register(
                authConfig: AuthenticationConfig,
                defaultOnUnauthorized: suspend (ApplicationCall) -> Unit
            ) {
                val config = DelegatingAuthProvider.Config(
                    name = name,
                    extractCredentials = { call ->
                        extractApiKey(call, configuredHeader, configuredPrefix)
                    },
                    authenticateCredentials = { _, raw ->
                        val candidate = raw as String
                        if (validator != null)
                            validator.invoke(candidate)
                        else
                            matchStaticKey(candidate, snapshot)
                    },
                    onUnauthorized = providerUnauthorized ?: defaultOnUnauthorized
                )
                authConfig.register(DelegatingAuthProvider(config))
            }
        }
    }

    /**
     * Extracts and trims the raw API key from [header] in [call], enforcing [expectedPrefix] if set.
     *
     * @param call incoming HTTP call.
     * @param header header name carrying the key.
     * @param expectedPrefix optional required prefix before the secret key.
     * @return extracted non-empty key string, or `null` when absent or malformed.
     */
    private fun extractApiKey(
        call: ApplicationCall,
        header: String,
        expectedPrefix: String?
    ): String? {
        val raw = call.request.headers[header]?.trim() ?: return null
        if (expectedPrefix == null)
            return raw.takeIf(String::isNotEmpty)
        if (!raw.startsWith(expectedPrefix, ignoreCase = true))
            return null
        return raw.substring(expectedPrefix.length)
            .trim()
            .takeIf(String::isNotEmpty)
    }

    /**
     * Verifies [candidate] against all registered [entries] in constant time.
     *
     * @param candidate raw API key presented by the caller.
     * @param entries pre-hashed static key entries.
     * @return matching [AuthPrincipal], or `null` if no entry matched.
     */
    private fun matchStaticKey(
        candidate: String,
        entries: List<HashedKeyEntry>
    ): AuthPrincipal? {
        val candidateDigest = sha256(candidate)
        var matched: AuthPrincipal? = null

        // Scan every entry without short-circuiting so response time does not leak which key matched.
        for (entry in entries) {
            if (MessageDigest.isEqual(candidateDigest, entry.digest))
                matched = entry.principal
        }

        return matched
    }

    /**
     * Computes the SHA-256 digest bytes of [raw].
     *
     * @param raw input string to hash.
     * @return 32-byte SHA-256 digest.
     */
    private fun sha256(raw: String): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
}

/**
 * Configuration DSL for a custom authentication provider registered via `custom(...)`.
 *
 * @property name unique provider identifier referenced by `@Secured(providers = [...])`.
 * @property onUnauthorized optional provider-specific HTTP 401 handler overriding the global handler.
 */
class CustomProviderConfig(
    val name: String
) {
    private var presentCheck: (ApplicationCall) -> Boolean = { true }
    private var handler: (suspend (ApplicationCall) -> AuthPrincipal?)? = null

    var onUnauthorized: (suspend (ApplicationCall) -> Unit)? = null

    /**
     * Defines when credentials are considered present for multi-provider fallback.
     *
     * When [predicate] returns `false`, Ktor records `NoCredentials` instead of
     * `InvalidCredentials`, allowing subsequent providers on the same route to run cleanly.
     *
     * @param predicate inspection function evaluated synchronously on the call.
     */
    fun presentWhen(predicate: (ApplicationCall) -> Boolean) {
        presentCheck = predicate
    }

    /**
     * Defines the authentication callback producing an [AuthPrincipal] or `null`.
     *
     * @param block suspend callback authenticating the [ApplicationCall].
     */
    fun authenticate(block: suspend (ApplicationCall) -> AuthPrincipal?) {
        handler = block
    }

    /**
     * Validates this configuration and builds a [RegisteredSecurityProvider].
     *
     * @return the configured custom [RegisteredSecurityProvider].
     */
    internal fun build(): RegisteredSecurityProvider {
        val authHandler = requireNotNull(handler) {
            "Custom provider '$name' requires an authenticate { ... } handler"
        }
        val predicate = presentCheck
        val providerUnauthorized = onUnauthorized

        return object : RegisteredSecurityProvider {
            override val name: String = this@CustomProviderConfig.name

            override fun register(
                authConfig: AuthenticationConfig,
                defaultOnUnauthorized: suspend (ApplicationCall) -> Unit
            ) {
                val config = DelegatingAuthProvider.Config(
                    name = name,
                    extractCredentials = { call ->
                        if (predicate(call))
                            Unit
                        else
                            null
                    },
                    authenticateCredentials = { call, _ -> authHandler(call) },
                    onUnauthorized = providerUnauthorized ?: defaultOnUnauthorized
                )
                authConfig.register(DelegatingAuthProvider(config))
            }
        }
    }
}

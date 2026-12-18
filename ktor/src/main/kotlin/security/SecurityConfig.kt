package fr.shikkanime.ktor.security

import fr.shikkanime.ktor.dtos.MessageDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey

internal val securityConfigAttributeKey: AttributeKey<SecurityConfiguration> =
    AttributeKey("ShikkanimeSecurityConfiguration")

internal data class SecurityConfiguration(
    val defaultPolicy: SecurityPolicy,
    val defaultRoles: Set<String>,
    val defaultScopes: Set<String>,
    val defaultProviders: List<String>,
    val registeredProviders: Set<String>,
    val onUnauthorized: suspend (ApplicationCall) -> Unit,
    val onForbidden: suspend (ApplicationCall) -> Unit
)

/**
 * Top-level configuration DSL passed to [Application.configureSecurity].
 *
 * @property defaultPolicy default authentication posture for routes without `@Secured` or `@Public`.
 * @property defaultRoles default roles required on routes protected by `SecurityPolicy.AUTHENTICATED`.
 * @property defaultScopes default scopes required on routes protected by `SecurityPolicy.AUTHENTICATED`.
 * @property defaultProviders ordered provider names used when `@Secured` omits `providers`
 * (defaults to all registered providers in declaration order).
 */
class SecurityConfigBuilder {
    private val providers = mutableListOf<RegisteredSecurityProvider>()
    private val providerNames = linkedSetOf<String>()
    private var unauthorizedHandler: (suspend (ApplicationCall) -> Unit)? = null
    private var forbiddenHandler: (suspend (ApplicationCall) -> Unit)? = null

    var defaultPolicy: SecurityPolicy = SecurityPolicy.PUBLIC
    var defaultRoles: Set<String> = emptySet()
    var defaultScopes: Set<String> = emptySet()
    var defaultProviders: List<String> = emptyList()

    /**
     * Overrides the default HTTP 401 response returned on missing or invalid credentials.
     *
     * @param handler suspend callback writing the unauthorized response.
     */
    fun onUnauthorized(handler: suspend (ApplicationCall) -> Unit) {
        unauthorizedHandler = handler
    }

    /**
     * Overrides the default HTTP 403 response returned when roles or scopes are insufficient.
     *
     * @param handler suspend callback writing the forbidden response.
     */
    fun onForbidden(handler: suspend (ApplicationCall) -> Unit) {
        forbiddenHandler = handler
    }

    /**
     * Registers a JWT authentication provider named [name].
     *
     * @param name unique provider identifier (defaults to [DEFAULT_JWT_PROVIDER]).
     * @param block configuration block for [JwtProviderConfig].
     */
    fun jwt(
        name: String = DEFAULT_JWT_PROVIDER,
        block: JwtProviderConfig.() -> Unit
    ) {
        registerProvider(
            JwtProviderConfig(name)
                .apply(block)
                .build()
        )
    }

    /**
     * Registers an API key authentication provider named [name].
     *
     * @param name unique provider identifier (defaults to [DEFAULT_API_KEY_PROVIDER]).
     * @param block configuration block for [ApiKeyProviderConfig].
     */
    fun apiKey(
        name: String = DEFAULT_API_KEY_PROVIDER,
        block: ApiKeyProviderConfig.() -> Unit
    ) {
        registerProvider(
            ApiKeyProviderConfig(name)
                .apply(block)
                .build()
        )
    }

    /**
     * Registers a custom authentication provider named [name].
     *
     * @param name unique provider identifier.
     * @param block configuration block for [CustomProviderConfig].
     */
    fun custom(
        name: String,
        block: CustomProviderConfig.() -> Unit
    ) {
        registerProvider(
            CustomProviderConfig(name)
                .apply(block)
                .build()
        )
    }

    /**
     * Validates and appends [provider] to the registered provider list.
     *
     * @param provider built security provider to register.
     */
    private fun registerProvider(provider: RegisteredSecurityProvider) {
        require(provider.name.isNotBlank()) { "Provider name cannot be blank" }
        require(providerNames.add(provider.name)) {
            "Duplicate authentication provider name '${provider.name}'"
        }
        providers.add(provider)
    }

    /**
     * Validates the configured DSL options and produces the immutable runtime configuration.
     *
     * @return the ordered providers alongside the resolved [SecurityConfiguration].
     */
    internal fun build(): Pair<List<RegisteredSecurityProvider>, SecurityConfiguration> {
        require(providers.isNotEmpty()) {
            "At least one authentication provider must be registered in configureSecurity"
        }

        if (defaultPolicy == SecurityPolicy.PUBLIC) {
            require(defaultRoles.isEmpty() && defaultScopes.isEmpty()) {
                "defaultRoles and defaultScopes require defaultPolicy = SecurityPolicy.AUTHENTICATED"
            }
        }

        val resolvedDefaultProviders = defaultProviders.ifEmpty {
            providers.map(RegisteredSecurityProvider::name)
        }
        val unknownDefaults = resolvedDefaultProviders.filter { it !in providerNames }
        require(unknownDefaults.isEmpty()) {
            "Unknown defaultProviders configured: $unknownDefaults (registered: $providerNames)"
        }

        val defaultUnauthorized: suspend (ApplicationCall) -> Unit = unauthorizedHandler
            ?: { call ->
                call.respond(HttpStatusCode.Unauthorized, MessageDto.error("Authentication required"))
            }
        val defaultForbidden: suspend (ApplicationCall) -> Unit = forbiddenHandler
            ?: { call ->
                call.respond(HttpStatusCode.Forbidden, MessageDto.error("Access denied"))
            }

        val configuration = SecurityConfiguration(
            defaultPolicy = defaultPolicy,
            defaultRoles = defaultRoles.toSet(),
            defaultScopes = defaultScopes.toSet(),
            defaultProviders = resolvedDefaultProviders,
            registeredProviders = providerNames.toSet(),
            onUnauthorized = defaultUnauthorized,
            onForbidden = defaultForbidden
        )
        return providers.toList() to configuration
    }
}

/**
 * Configures project-wide authentication providers, default security policy, and failure handlers.
 *
 * Call this before `ControllerBinder.register(...)` (or after/before `configureDefaultModules()`
 * because `HealthController` is explicitly marked `@Public`). Configuration state is isolated to
 * this [Application] instance via attributes so parallel test applications remain independent.
 *
 * @receiver Ktor [Application] receiving security configuration.
 * @param block DSL block declaring providers and default policy.
 */
fun Application.configureSecurity(block: SecurityConfigBuilder.() -> Unit) {
    check(!attributes.contains(securityConfigAttributeKey)) {
        "configureSecurity has already been called on this Application"
    }

    val (providers, configuration) = SecurityConfigBuilder()
        .apply(block)
        .build()

    install(Authentication) {
        providers.forEach { provider ->
            provider.register(this, configuration.onUnauthorized)
        }
    }

    attributes.put(securityConfigAttributeKey, configuration)
}

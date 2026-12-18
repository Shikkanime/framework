package fr.shikkanime.ktor.security

import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal

/**
 * Framework-owned authenticated identity exposed to controllers and authorization checks.
 *
 * Keeps downstream projects decoupled from third-party token libraries while supporting both
 * stateless tokens and domain-enriched principals.
 *
 * @property subject stable identifier of the authenticated subject (for example a user UUID or service name).
 * @property roles role names granted to the subject.
 * @property scopes fine-grained permission scopes granted to the subject.
 * @property provider name of the configured authentication provider that authenticated this subject.
 * @property attributes additional non-standard attributes attached by the authenticating provider.
 */
interface AuthPrincipal {
    val subject: String
    val roles: Set<String>
    val scopes: Set<String>
    val provider: String
    val attributes: Map<String, Any?>
}

/**
 * Default immutable [AuthPrincipal] implementation used by built-in providers.
 *
 * @property subject stable identifier of the authenticated subject.
 * @property roles role names granted to the subject.
 * @property scopes permission scopes granted to the subject.
 * @property provider name of the authenticating provider.
 * @property attributes additional provider-supplied metadata.
 */
data class DefaultAuthPrincipal(
    override val subject: String,
    override val roles: Set<String> = emptySet(),
    override val scopes: Set<String> = emptySet(),
    override val provider: String,
    override val attributes: Map<String, Any?> = emptyMap()
) : AuthPrincipal

/**
 * Returns the authenticated [AuthPrincipal] attached to this call, or `null` when anonymous.
 *
 * @receiver active Ktor application call.
 * @return the authenticated [AuthPrincipal], or `null` if no principal is present.
 */
fun ApplicationCall.authPrincipal(): AuthPrincipal? =
    principal<AuthPrincipal>()

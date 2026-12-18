package fr.shikkanime.ktor.security

/**
 * Application-wide default security posture applied to controller routes without explicit
 * `@Secured` or `@Public` annotations.
 *
 * - `PUBLIC`: routes are accessible without authentication unless annotated with `@Secured`.
 * - `AUTHENTICATED`: routes require authentication unless explicitly annotated with `@Public`.
 */
enum class SecurityPolicy {
    PUBLIC,
    AUTHENTICATED
}

/**
 * Raised when a non-nullable `@CurrentPrincipal` parameter cannot be resolved from the call.
 *
 * Translated by the request pipeline into an HTTP 401 response without exposing internal details.
 */
class MissingPrincipalException(message: String) : RuntimeException(message)

/**
 * Raised when a `@CurrentPrincipal` parameter type is incompatible with the authenticated
 * [AuthPrincipal] instance.
 *
 * Translated by the request pipeline into an HTTP 403 response without exposing internal details.
 */
class PrincipalTypeMismatchException(message: String) : RuntimeException(message)

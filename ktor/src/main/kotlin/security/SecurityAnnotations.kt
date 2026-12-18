package fr.shikkanime.ktor.security

/**
 * Controls how multiple role or scope requirements on [Secured] are evaluated.
 *
 * - `ANY`: grants access when the principal holds at least one required role or scope.
 * - `ALL`: grants access only when the principal holds every required role and scope.
 */
enum class AccessMatch {
    ANY,
    ALL
}

/**
 * Marks a controller class, controller method, or custom meta-annotation as requiring
 * authentication and optional role or scope authorization.
 *
 * Method-level annotations override class-level annotations, and both override the application
 * default policy configured via `configureSecurity`. When [optional] is `true`, unauthenticated
 * requests reach the handler with a `null` principal instead of failing with HTTP 401.
 *
 * @property roles required role names (checked against `AuthPrincipal.roles`).
 * @property scopes required permission scopes (checked against `AuthPrincipal.scopes`).
 * @property providers named authentication providers allowed for this route; empty uses the
 * configured default providers.
 * @property optional whether unauthenticated requests are allowed to proceed without a principal.
 * @property match evaluation mode across required [roles] and [scopes].
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Secured(
    val roles: Array<String> = [],
    val scopes: Array<String> = [],
    val providers: Array<String> = [],
    val optional: Boolean = false,
    val match: AccessMatch = AccessMatch.ANY
)

/**
 * Explicitly marks a controller class, controller method, or custom meta-annotation as publicly
 * accessible without authentication.
 *
 * Used to open individual endpoints inside a `@Secured` controller or an application configured
 * with `SecurityPolicy.AUTHENTICATED`.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Public

/**
 * Binds the authenticated [AuthPrincipal] or its subject to the annotated controller parameter.
 *
 * Supported parameter types are `String`, `kotlin.uuid.Uuid`, [AuthPrincipal], and any custom
 * subtype returned by a project's authentication provider. On optional routes (`@Secured(optional = true)`),
 * the parameter must be nullable.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
annotation class CurrentPrincipal

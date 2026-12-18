package fr.shikkanime.ktor

import fr.shikkanime.ktor.security.RouteSecurityRequirement
import fr.shikkanime.ktor.security.SecurityConfiguration
import fr.shikkanime.ktor.security.SecurityRouteResolver
import fr.shikkanime.ktor.security.authPrincipal
import fr.shikkanime.ktor.security.securityConfigAttributeKey
import io.ktor.server.auth.authenticate
import io.ktor.server.routing.*
import io.ktor.server.routing.openapi.*
import io.ktor.utils.io.*
import kotlin.reflect.KFunction
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.functions
import kotlin.reflect.full.hasAnnotation

private data class MappedEndpoint(
    val verb: String,
    val path: String
)

/**
 * Discovers annotated controller methods and registers them in a Ktor routing tree.
 *
 * Only instances annotated with [RestController] are considered. Methods annotated with
 * [GetMapping], [PostMapping], or [PatchMapping] are bound below the controller path and delegated
 * to [ControllerRequestHandler]. OpenAPI metadata is generated from the endpoint annotations, and
 * `@Secured` / `@Public` rules (plus the application's default security policy) are enforced at
 * registration and request time.
 */
object ControllerBinder {
    /**
     * Registers every supported endpoint declared by [instances].
     *
     * Objects without [RestController] are ignored, as are methods without a supported mapping
     * annotation. If a method has several mapping annotations, their precedence is GET, POST, then
     * PATCH.
     *
     * @param routing Ktor routing tree receiving the generated routes.
     * @param instances initialized controller instances whose methods should be bound.
     */
    fun register(routing: Routing, instances: List<Any>) {
        val securityConfig = routing.application.attributes.getOrNull(securityConfigAttributeKey)

        instances.forEach { instance ->
            val kClass = instance::class
            val restController = kClass.findAnnotation<RestController>() ?: return@forEach

            @OptIn(ExperimentalKtorApi::class)
            routing.route(restController.path) {
                kClass.functions.forEach { kFunction ->
                    val endpoint = resolveEndpoint(kFunction) ?: return@forEach
                    val requirement = SecurityRouteResolver.resolve(kClass, kFunction, securityConfig)
                    val baseHandler = ControllerRequestHandler.create(kClass, kFunction, instance)
                    bindEndpoint(this, kFunction, endpoint, requirement, securityConfig, baseHandler)
                }
            }
        }
    }

    /**
     * Resolves the HTTP verb and relative path from a mapped controller method.
     *
     * @param kFunction controller method to inspect.
     * @return the mapped HTTP verb and path, or `null` if no mapping annotation is present.
     */
    private fun resolveEndpoint(kFunction: KFunction<*>): MappedEndpoint? =
        when {
            kFunction.hasAnnotation<GetMapping>() ->
                MappedEndpoint("get", kFunction.findAnnotation<GetMapping>()!!.path)

            kFunction.hasAnnotation<PostMapping>() ->
                MappedEndpoint("post", kFunction.findAnnotation<PostMapping>()!!.path)

            kFunction.hasAnnotation<PatchMapping>() ->
                MappedEndpoint("patch", kFunction.findAnnotation<PatchMapping>()!!.path)

            else -> null
        }

    /**
     * Binds [kFunction] onto [route], wrapping it in Ktor `authenticate` when required.
     *
     * @param route parent Ktor route node.
     * @param kFunction controller method being registered.
     * @param endpoint HTTP verb and path resolved for [kFunction].
     * @param requirement effective security requirement resolved for [kFunction].
     * @param securityConfig application security configuration, or `null` if unconfigured.
     * @param baseHandler underlying controller invocation handler.
     */
    @OptIn(ExperimentalKtorApi::class)
    private fun bindEndpoint(
        route: Route,
        kFunction: KFunction<*>,
        endpoint: MappedEndpoint,
        requirement: RouteSecurityRequirement,
        securityConfig: SecurityConfiguration?,
        baseHandler: suspend RoutingContext.() -> Unit
    ) {
        if (requirement is RouteSecurityRequirement.Protected) {
            val guardedHandler = wrapAuthorization(requirement, securityConfig!!, baseHandler)
            route.authenticate(*requirement.providers.toTypedArray(), optional = requirement.optional) {
                registerVerb(this, endpoint, guardedHandler)
                    .describe { describeOperation(kFunction, requirement) }
            }
            return
        }

        registerVerb(route, endpoint, baseHandler)
            .describe { describeOperation(kFunction, requirement) }
    }

    /**
     * Wraps [baseHandler] with role and scope authorization checks executed before body parsing.
     *
     * @param requirement route protection requirements.
     * @param securityConfig application security configuration providing the 403 handler.
     * @param baseHandler underlying controller invocation handler.
     * @return handler enforcing role/scope constraints prior to invoking [baseHandler].
     */
    private fun wrapAuthorization(
        requirement: RouteSecurityRequirement.Protected,
        securityConfig: SecurityConfiguration,
        baseHandler: suspend RoutingContext.() -> Unit
    ): suspend RoutingContext.() -> Unit {
        if (requirement.roles.isEmpty() && requirement.scopes.isEmpty())
            return baseHandler

        return {
            val principal = call.authPrincipal()
            if (principal != null && !SecurityRouteResolver.isAuthorized(principal, requirement))
                securityConfig.onForbidden(call)
            else
                baseHandler()
        }
    }

    /**
     * Registers [handler] on [route] for the HTTP verb defined in [endpoint].
     *
     * @param route target Ktor route builder.
     * @param endpoint HTTP verb and relative path.
     * @param handler Ktor routing handler to invoke.
     * @return the registered Ktor [Route].
     */
    private fun registerVerb(
        route: Route,
        endpoint: MappedEndpoint,
        handler: suspend RoutingContext.() -> Unit
    ): Route =
        when (endpoint.verb) {
            "get" -> route.get(endpoint.path, handler)
            "post" -> route.post(endpoint.path, handler)
            else -> route.patch(endpoint.path, handler)
        }
}

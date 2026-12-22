package fr.shikkanime.ktor.security

import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.isSubclassOf
import kotlin.uuid.Uuid

internal sealed interface RouteSecurityRequirement {
    data object Public : RouteSecurityRequirement

    data class Protected(
        val roles: Set<String>,
        val scopes: Set<String>,
        val providers: List<String>,
        val optional: Boolean,
        val match: AccessMatch
    ) : RouteSecurityRequirement
}

private data class TargetSecurityAnnotation(
    val isPublic: Boolean,
    val secured: Secured?
)

internal object SecurityRouteResolver {
    /**
     * Resolves and validates the effective security requirement for [function] in [controllerClass].
     *
     * @param controllerClass controller class declaring [function].
     * @param function mapped endpoint method being registered.
     * @param config application security configuration, or `null` if unconfigured.
     * @return resolved [RouteSecurityRequirement] for the route.
     */
    fun resolve(
        controllerClass: KClass<*>,
        function: KFunction<*>,
        config: SecurityConfiguration?
    ): RouteSecurityRequirement {
        val location = "${controllerClass.simpleName}.${function.name}"
        val methodTarget = inspectAnnotations(function.annotations, location)
        val classTarget = inspectAnnotations(
            controllerClass.annotations,
            controllerClass.simpleName ?: "UnknownController"
        )

        val requirement = resolveEffectiveRequirement(methodTarget, classTarget, config, location)
        validatePrincipalParameters(function, requirement, location)
        return requirement
    }

    /**
     * Checks whether [principal] satisfies all role and scope requirements of [requirement].
     *
     * @param principal authenticated identity attached to the current call.
     * @param requirement protection rules declared on the route.
     * @return `true` when access is granted, or `false` to trigger HTTP 403.
     */
    fun isAuthorized(
        principal: AuthPrincipal,
        requirement: RouteSecurityRequirement.Protected
    ): Boolean {
        if (requirement.roles.isEmpty() && requirement.scopes.isEmpty())
            return true

        return when (requirement.match) {
            AccessMatch.ANY -> {
                val roleHit = requirement.roles.any { it in principal.roles }
                val scopeHit = requirement.scopes.any { it in principal.scopes }
                roleHit || scopeHit
            }

            AccessMatch.ALL -> {
                val allRoles = requirement.roles.all { it in principal.roles }
                val allScopes = requirement.scopes.all { it in principal.scopes }
                allRoles && allScopes
            }
        }
    }

    /**
     * Discovers direct and 1-level meta-annotated `@Public` / `@Secured` markers on [directAnnotations].
     *
     * @param directAnnotations annotations declared directly on a class or method.
     * @param targetName human-readable location included in startup error messages.
     * @return discovered security markers for that target level.
     */
    private fun inspectAnnotations(
        directAnnotations: List<Annotation>,
        targetName: String
    ): TargetSecurityAnnotation {
        val securedList = mutableListOf<Secured>()
        var hasPublic = false

        for (annotation in directAnnotations) {
            if (annotation is Public)
                hasPublic = true
            if (annotation is Secured)
                securedList.add(annotation)

            for (meta in annotation.annotationClass.annotations) {
                if (meta is Public)
                    hasPublic = true
                if (meta is Secured)
                    securedList.add(meta)
            }
        }

        check(!(hasPublic && securedList.isNotEmpty())) {
            "Conflicting @Secured and @Public annotations on $targetName"
        }
        check(securedList.size <= 1) {
            "Multiple @Secured annotations on $targetName are not allowed"
        }

        return TargetSecurityAnnotation(
            isPublic = hasPublic,
            secured = securedList.firstOrNull()
        )
    }

    /**
     * Applies precedence (method > class > application default policy) to resolve route security.
     *
     * @param methodTarget annotations discovered on the method.
     * @param classTarget annotations discovered on the enclosing controller class.
     * @param config application security configuration, or `null` if unconfigured.
     * @param location human-readable `Class.method` identifier.
     * @return effective [RouteSecurityRequirement] for the route.
     */
    private fun resolveEffectiveRequirement(
        methodTarget: TargetSecurityAnnotation,
        classTarget: TargetSecurityAnnotation,
        config: SecurityConfiguration?,
        location: String
    ): RouteSecurityRequirement {
        if (methodTarget.isPublic)
            return RouteSecurityRequirement.Public
        if (methodTarget.secured != null)
            return buildProtectedRequirement(methodTarget.secured, config, location)
        if (classTarget.isPublic)
            return RouteSecurityRequirement.Public
        if (classTarget.secured != null)
            return buildProtectedRequirement(classTarget.secured, config, location)

        if (config?.defaultPolicy == SecurityPolicy.AUTHENTICATED)
            return RouteSecurityRequirement.Protected(
                roles = config.defaultRoles,
                scopes = config.defaultScopes,
                providers = config.defaultProviders,
                optional = false,
                match = AccessMatch.ANY
            )

        return RouteSecurityRequirement.Public
    }

    /**
     * Builds and validates a [RouteSecurityRequirement.Protected] from [secured] and [config].
     *
     * @param secured annotation supplying role, scope, provider, and optional flags.
     * @param config application security configuration, must not be `null`.
     * @param location human-readable `Class.method` identifier.
     * @return validated [RouteSecurityRequirement.Protected].
     */
    private fun buildProtectedRequirement(
        secured: Secured,
        config: SecurityConfiguration?,
        location: String
    ): RouteSecurityRequirement.Protected {
        checkNotNull(config) {
            "Route $location requires authentication, but configureSecurity { ... } was never called"
        }

        val roles = secured.roles
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        val scopes = secured.scopes
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

        check(!(secured.optional && (roles.isNotEmpty() || scopes.isNotEmpty()))) {
            "Route $location cannot combine @Secured(optional = true) with roles or scopes"
        }

        val providers = if (secured.providers.isEmpty())
            config.defaultProviders
        else
            secured.providers.toList()

        val unknownProviders = providers.filter { it !in config.registeredProviders }
        check(unknownProviders.isEmpty()) {
            "Route $location references unknown security provider(s): $unknownProviders"
        }

        return RouteSecurityRequirement.Protected(
            roles = roles,
            scopes = scopes,
            providers = providers,
            optional = secured.optional,
            match = secured.match
        )
    }

    /**
     * Validates all `@CurrentPrincipal` parameters declared by [function] against [requirement].
     *
     * @param function controller endpoint method being registered.
     * @param requirement resolved protection requirement for [function].
     * @param location human-readable `Class.method` identifier.
     */
    private fun validatePrincipalParameters(
        function: KFunction<*>,
        requirement: RouteSecurityRequirement,
        location: String
    ) {
        val principalParams = function.parameters.filter { it.hasAnnotation<CurrentPrincipal>() }
        if (principalParams.isEmpty())
            return

        check(requirement is RouteSecurityRequirement.Protected) {
            "Route $location declares @CurrentPrincipal on a @Public route"
        }

        principalParams.forEach { param ->
            validateSinglePrincipalParam(param, requirement, location)
        }
    }

    /**
     * Validates nullability and Kotlin type compatibility of one `@CurrentPrincipal` parameter.
     *
     * @param param parameter annotated with `@CurrentPrincipal`.
     * @param requirement resolved protection requirement for the enclosing route.
     * @param location human-readable `Class.method` identifier.
     */
    private fun validateSinglePrincipalParam(
        param: KParameter,
        requirement: RouteSecurityRequirement.Protected,
        location: String
    ) {
        if (requirement.optional) {
            check(param.type.isMarkedNullable) {
                "Route $location has optional authentication: @CurrentPrincipal parameter " +
                    "'${param.name}' must be nullable"
            }
        }

        val classifier = param.type.classifier as? KClass<*>
        val supported = classifier != null && (
            classifier == String::class ||
                classifier == Uuid::class ||
                classifier.isSubclassOf(AuthPrincipal::class)
            )
        check(supported) {
            "Route $location has unsupported @CurrentPrincipal type on parameter '${param.name}': " +
                "expected String, Uuid, or AuthPrincipal subtype"
        }
    }
}

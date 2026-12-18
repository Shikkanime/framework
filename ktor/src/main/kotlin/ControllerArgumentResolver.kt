package fr.shikkanime.ktor

import fr.shikkanime.ktor.security.CurrentPrincipal
import fr.shikkanime.ktor.security.MissingPrincipalException
import fr.shikkanime.ktor.security.PrincipalTypeMismatchException
import fr.shikkanime.ktor.security.authPrincipal
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.jvmErasure
import kotlin.uuid.Uuid

/**
 * Resolves controller function arguments from a Ktor application call.
 */
internal object ControllerArgumentResolver {
    /**
     * Converts a textual parameter to the type of [kParameter], refusing a required parameter whose
     * value does not match its type.
     *
     * A nullable parameter is optional by nature: an unconvertible value resolves to `null`, exactly
     * like an absent value, so an optional parameter never refuses the request. A non-nullable
     * parameter is required: an unconvertible value is a client error.
     *
     * @param kParameter controller function parameter being resolved.
     * @param name HTTP name of the parameter, used in the refusal message.
     * @param stringValue raw parameter value.
     * @return the converted value, or `null` for a nullable parameter with no convertible value.
     * @throws InvalidParameterException when a non-nullable parameter value fails its conversion.
     */
    private fun parseParameter(kParameter: KParameter, name: String, stringValue: String): Any? {
        val kClass = kParameter.type.classifier as? KClass<*>
        val parsed = parseValue(kClass, stringValue)

        if (!kParameter.type.isMarkedNullable && parsed == null)
            throw InvalidParameterException(
                "Parameter '$name' must be a valid ${kClass?.simpleName ?: "value"}"
            )

        return parsed
    }

    /**
     * Converts a textual HTTP parameter to the type expected by a controller function.
     *
     * Supported conversions are strings, integers, longs, doubles, strict booleans, enum constants,
     * and UUIDs. Unsupported target types retain their original string representation.
     *
     * @param kClass expected runtime class, or `null` when it cannot be determined.
     * @param stringValue raw parameter value.
     * @return the converted value, or `null` when a supported conversion fails.
     */
    private fun parseValue(kClass: KClass<*>?, stringValue: String): Any? =
        when {
            kClass == null -> stringValue
            kClass == String::class -> stringValue
            kClass == Int::class -> stringValue.toIntOrNull()
            kClass == Long::class -> stringValue.toLongOrNull()
            kClass == Double::class -> stringValue.toDoubleOrNull()
            kClass == Boolean::class -> stringValue.toBooleanStrictOrNull()
            kClass.java.isEnum ->
                kClass.java.enumConstants.firstOrNull {
                    (it as Enum<*>).name.equals(stringValue, ignoreCase = true)
                }

            kClass == Uuid::class -> Uuid.parseOrNull(stringValue)
            else -> stringValue
        }

    /**
     * Builds a value object from the query parameters of the request.
     *
     * Each parameter of the primary constructor is read from the query string by name: an absent
     * value keeps the constructor default when the parameter declares one, resolves to `null` when
     * the parameter is nullable, and is refused when it is required.
     *
     * @param call current Ktor application call.
     * @param kParameter controller function parameter carrying [ModelAttribute].
     * @return the value object built from the query parameters.
     * @throws InvalidParameterException when the type has no primary constructor, or when a required
     * property is absent or cannot be converted.
     */
    private fun resolveModelAttribute(call: ApplicationCall, kParameter: KParameter): Any {
        val kClass = kParameter.type.classifier as? KClass<*>
            ?: throw InvalidParameterException(
                "Parameter '${kParameter.name}' must be a class annotated with @ModelAttribute"
            )
        val constructor = kClass.primaryConstructor
            ?: throw InvalidParameterException(
                "Class ${kClass.simpleName} must declare a primary constructor"
            )

        val arguments = constructor.parameters.mapNotNull { property ->
            val name = property.name ?: return@mapNotNull null
            val stringValue = call.request.queryParameters[name]

            when {
                stringValue != null -> property to parseParameter(property, name, stringValue)
                property.type.isMarkedNullable -> property to null
                property.isOptional -> null
                else -> throw InvalidParameterException("Parameter '$name' is required")
            }
        }
            .toMap()

        return constructor.callBy(arguments)
    }

    /**
     * Builds the argument map used to invoke [function] through Kotlin reflection.
     *
     * Query and path values are read from [call], request bodies are deserialized by Ktor, and the
     * controller [instance] is associated with the function's instance parameter.
     *
     * @param call current Ktor application call.
     * @param function controller function being invoked.
     * @param instance controller instance receiving the call.
     * @return parameters and resolved values suitable for `callSuspendBy`.
     */
    suspend fun resolve(
        call: ApplicationCall,
        function: KFunction<*>,
        instance: Any
    ): Map<KParameter, Any?> {
        val args = mutableMapOf<KParameter, Any?>()
        val instanceParameter = function.parameters.firstOrNull { it.kind == KParameter.Kind.INSTANCE }

        if (instanceParameter != null)
            args[instanceParameter] = instance

        for (kParameter in function.parameters)
            resolveAnnotatedParameter(call, kParameter, args)

        return args
    }

    /**
     * Populates [args] for [kParameter] based on its binding annotation, if any.
     *
     * @param call current Ktor application call.
     * @param kParameter parameter to inspect and resolve.
     * @param args mutable argument map populated for invocation.
     */
    private suspend fun resolveAnnotatedParameter(
        call: ApplicationCall,
        kParameter: KParameter,
        args: MutableMap<KParameter, Any?>
    ) {
        when {
            kParameter.hasAnnotation<QueryParam>() ->
                resolveQueryParam(call, kParameter, args)

            kParameter.hasAnnotation<ModelAttribute>() ->
                args[kParameter] = resolveModelAttribute(call, kParameter)

            kParameter.hasAnnotation<PathParam>() ->
                resolvePathParam(call, kParameter, args)

            kParameter.hasAnnotation<HttpHeader>() ->
                resolveHttpHeader(call, kParameter, args)

            kParameter.hasAnnotation<RequestBody>() ->
                args[kParameter] = call.receive(kParameter.type.jvmErasure)

            kParameter.hasAnnotation<CurrentPrincipal>() ->
                args[kParameter] = resolveCurrentPrincipal(call, kParameter)
        }
    }

    /**
     * Resolves a [CurrentPrincipal]-annotated parameter from the call's authenticated principal.
     *
     * @param call current Ktor application call.
     * @param kParameter parameter annotated with [CurrentPrincipal].
     * @return the resolved subject or principal, or `null` when anonymous on a nullable parameter.
     * @throws MissingPrincipalException when the principal is absent on a non-nullable parameter
     * or when a `Uuid` subject cannot be parsed.
     * @throws PrincipalTypeMismatchException when the authenticated principal is incompatible
     * with the parameter type.
     */
    private fun resolveCurrentPrincipal(
        call: ApplicationCall,
        kParameter: KParameter
    ): Any? {
        val principal = call.authPrincipal()
        if (principal == null) {
            if (kParameter.type.isMarkedNullable)
                return null
            throw MissingPrincipalException("Authentication principal is required")
        }

        val targetClass = kParameter.type.classifier as? KClass<*>
        return when {
            targetClass == String::class -> principal.subject
            targetClass == Uuid::class ->
                Uuid.parseOrNull(principal.subject)
                    ?: throw MissingPrincipalException("Authenticated subject is not a valid UUID")

            targetClass != null && targetClass.isInstance(principal) -> principal
            else ->
                throw PrincipalTypeMismatchException(
                    "Expected principal of type ${targetClass?.simpleName ?: "AuthPrincipal"}"
                )
        }
    }

    /**
     * Resolves a [QueryParam]-annotated parameter from the request query string.
     *
     * @param call current Ktor application call.
     * @param kParameter parameter annotated with [QueryParam].
     * @param args mutable argument map populated for invocation.
     */
    private fun resolveQueryParam(
        call: ApplicationCall,
        kParameter: KParameter,
        args: MutableMap<KParameter, Any?>
    ) {
        val annotation = kParameter.findAnnotation<QueryParam>()!!
        val stringValue = call.request.queryParameters[annotation.name]
        if (stringValue != null)
            args[kParameter] = parseParameter(kParameter, annotation.name, stringValue)
        else if (!annotation.required && kParameter.type.isMarkedNullable)
            args[kParameter] = null
    }

    /**
     * Resolves a [PathParam]-annotated parameter from Ktor route parameters.
     *
     * @param call current Ktor application call.
     * @param kParameter parameter annotated with [PathParam].
     * @param args mutable argument map populated for invocation.
     */
    private fun resolvePathParam(
        call: ApplicationCall,
        kParameter: KParameter,
        args: MutableMap<KParameter, Any?>
    ) {
        val annotation = kParameter.findAnnotation<PathParam>()!!
        val stringValue = call.parameters[annotation.name]
        if (stringValue != null)
            args[kParameter] = parseParameter(kParameter, annotation.name, stringValue)
    }

    /**
     * Resolves an [HttpHeader]-annotated parameter from request headers.
     *
     * @param call current Ktor application call.
     * @param kParameter parameter annotated with [HttpHeader].
     * @param args mutable argument map populated for invocation.
     * @throws InvalidParameterException when a required header is absent.
     */
    private fun resolveHttpHeader(
        call: ApplicationCall,
        kParameter: KParameter,
        args: MutableMap<KParameter, Any?>
    ) {
        val annotation = kParameter.findAnnotation<HttpHeader>()!!
        val stringValue = call.request.headers[annotation.name]
        when {
            stringValue != null ->
                args[kParameter] = parseParameter(kParameter, annotation.name, stringValue)

            !annotation.required && kParameter.type.isMarkedNullable ->
                args[kParameter] = null

            annotation.required ->
                throw InvalidParameterException("Header '${annotation.name}' is required")
        }
    }
}

package fr.shikkanime.ktor

import fr.shikkanime.core.LoggerFactory
import fr.shikkanime.ktor.dtos.MessageDto
import fr.shikkanime.ktor.security.MissingPrincipalException
import fr.shikkanime.ktor.security.PrincipalTypeMismatchException
import fr.shikkanime.ktor.security.securityConfigAttributeKey
import fr.shikkanime.validator.Validator
import fr.shikkanime.validator.exceptions.ObjectNotValidException
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingContext
import io.ktor.util.reflect.TypeInfo
import io.ktor.utils.io.InternalAPI
import java.lang.reflect.InvocationTargetException
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.full.callSuspendBy
import kotlin.reflect.full.hasAnnotation

/**
 * Creates Ktor handlers that invoke controller functions and translate their results to responses.
 */
internal object ControllerRequestHandler {
    private const val MILLIS_IN_NANOSECONDS = 1_000_000.0
    private const val KIBIBYTE = 1_024.0
    private const val KIBIBYTE_FORMAT = "%.2f KiB"
    private const val MEBIBYTE = 1_048_576.0
    private const val MEBIBYTE_FORMAT = "%.2f MiB"

    private val logger = LoggerFactory.getLogger()

    /**
     * Creates a request handler for one reflected controller function.
     *
     * Arguments are resolved from the request, values annotated with [Valid] are validated, and
     * [ResponseEntity] results control the response status. Validation failures produce HTTP 400;
     * all other failures produce HTTP 500. Request duration and response size are logged.
     *
     * @param controllerClass runtime class used in request logs.
     * @param function controller function to invoke.
     * @param instance controller instance receiving the invocation.
     * @return a Ktor routing handler for the function.
     */
    fun create(
        controllerClass: KClass<*>,
        function: KFunction<*>,
        instance: Any
    ): suspend RoutingContext.() -> Unit =
        {
            logger.info("Start - ${controllerClass.simpleName}.${function.name}")
            val start = System.nanoTime()
            try {
                invokeAndRespond(call, function, instance)
            } catch (exception: Exception) {
                respondWithFailure(call, exception)
            }

            val durationMs = (System.nanoTime() - start) / MILLIS_IN_NANOSECONDS
            val sizeLog = call.attributes.getOrNull(ResponseSizeAttribute)
                ?.let(::formatBytes)
                ?: "NaN"

            logger.info(
                "End - ${controllerClass.simpleName}.${function.name} " +
                    "(${"%.2f ms".format(durationMs)}; $sizeLog)"
            )
        }

    /**
     * Resolves arguments, validates `@Valid` inputs, invokes [function], and writes the HTTP response.
     *
     * @param call active Ktor application call.
     * @param function controller function to invoke.
     * @param instance controller instance receiving the invocation.
     */
    private suspend fun invokeAndRespond(
        call: ApplicationCall,
        function: KFunction<*>,
        instance: Any
    ) {
        // Argument resolution belongs to the guarded part: a malformed parameter is a client
        // error and must reach the refusal below, not escape to a 500.
        val args = ControllerArgumentResolver.resolve(call, function, instance)

        args.filter { (kParameter, value) -> kParameter.hasAnnotation<Valid>() && value != null }
            .forEach { (_, value) -> Validator.validate(value!!) }

        val typeInfo = responseTypeInfo(function)
        val result = function.callSuspendBy(args)
        respondWithResult(call, result, typeInfo)
    }

    /**
     * Writes [result] to [call], honoring [ResponseEntity] status codes and optional [typeInfo].
     *
     * @param call active Ktor application call.
     * @param result return value from the controller function.
     * @param typeInfo declared body type metadata for generic response serialization.
     */
    private suspend fun respondWithResult(
        call: ApplicationCall,
        result: Any?,
        typeInfo: TypeInfo?
    ) {
        if (result is ResponseEntity<*>) {
            val payload = result.body ?: ""
            if (typeInfo == null)
                call.respond(result.status, payload)
            else
                call.respond(result.status, payload, typeInfo)
            return
        }

        val payload = result ?: ""
        if (typeInfo == null)
            call.respond(payload)
        else
            call.respond(payload, typeInfo)
    }

    /**
     * Maps a controller invocation failure to an HTTP 400 or HTTP 500 [MessageDto] response.
     *
     * @param call active Ktor application call.
     * @param exception exception thrown during argument resolution, validation, or invocation.
     */
    private suspend fun respondWithFailure(call: ApplicationCall, exception: Exception) {
        val cause = (exception as? InvocationTargetException)?.targetException ?: exception

        when (cause) {
            is MissingPrincipalException -> {
                val handler = call.application.attributes.getOrNull(securityConfigAttributeKey)
                    ?.onUnauthorized
                if (handler != null) {
                    handler(call)
                } else {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        MessageDto.error("Authentication required")
                    )
                }
            }

            is PrincipalTypeMismatchException -> {
                val handler = call.application.attributes.getOrNull(securityConfigAttributeKey)
                    ?.onForbidden
                if (handler != null) {
                    handler(call)
                } else {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        MessageDto.error("Access denied")
                    )
                }
            }

            is ObjectNotValidException -> {
                cause.printStackTrace()
                call.respond(HttpStatusCode.BadRequest, MessageDto.error(cause.message))
            }

            is InvalidParameterException -> {
                cause.printStackTrace()
                call.respond(HttpStatusCode.BadRequest, MessageDto.error(cause.message))
            }

            else -> {
                cause.printStackTrace()
                call.respond(
                    HttpStatusCode.InternalServerError,
                    MessageDto.error("An unexpected error occurred")
                )
            }
        }
    }

    /**
     * Resolves the serialization type of the body a controller function declares.
     *
     * Ktor serializes a response from the type the call site knows, and [ControllerRequestHandler]
     * invokes every function through a star-projected return type. A generic body - a `PageDto<T>`,
     * a `List<T>` - would therefore lose its type arguments and fail to find a serializer. The
     * declared return type carries them; a `ResponseEntity<T>` exposes the body as its first type
     * argument, and a plain return type is the body itself.
     *
     * `Any` deliberately answers `null`: a route that declares no precise type keeps Ktor's runtime
     * lookup, which is how an error payload of another type reaches the same declaration.
     *
     * @param function controller function whose declared return type is read.
     * @return the body type, or `null` when the declaration does not describe one precisely.
     */
    @OptIn(InternalAPI::class) // Ktor marks the constructor its deprecation points to as internal.
    private fun responseTypeInfo(function: KFunction<*>): TypeInfo? {
        val declared = function.returnType
        val bodyType = if (declared.classifier == ResponseEntity::class)
            declared.arguments.firstOrNull()?.type
        else
            declared
        if (bodyType == null)
            return null

        val type = bodyType.classifier as? KClass<*> ?: return null

        return if (type == Any::class)
            null
        else
            TypeInfo(type, bodyType.isMarkedNullable, bodyType)
    }

    /**
     * Formats a byte count using bytes, kibibytes, or mebibytes.
     *
     * @param bytes non-negative response size in bytes.
     * @return human-readable binary size.
     */
    private fun formatBytes(bytes: Long): String =
        when {
            bytes < KIBIBYTE -> "$bytes B"
            bytes < MEBIBYTE -> KIBIBYTE_FORMAT.format(bytes / KIBIBYTE)
            else -> MEBIBYTE_FORMAT.format(bytes / MEBIBYTE)
        }
}

package fr.shikkanime.ktor

import fr.shikkanime.ktor.dtos.ErrorMessageDto
import fr.shikkanime.ktor.security.RouteSecurityRequirement
import io.ktor.http.*
import io.ktor.openapi.Operation as OpenApiOperation
import io.ktor.openapi.Responses
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KTypeProjection
import kotlin.reflect.full.*

/**
 * Adds annotation-based OpenAPI metadata for a controller function to this operation.
 *
 * Metadata is emitted only when [kFunction] has [Operation]. Parameter schemas
 * come from [QueryParam], [PathParam] and [HttpHeader], the body schema comes from [RequestBody], and response
 * schemas come from [ApiResponse] or [ApiResponses].
 *
 * @param kFunction controller function whose annotations describe the operation.
 * @param securityRequirement resolved route security requirement used to document 401/403 answers.
 */
internal fun OpenApiOperation.Builder.describeOperation(
    kFunction: KFunction<*>,
    securityRequirement: RouteSecurityRequirement = RouteSecurityRequirement.Public
) {
    val operation = kFunction.findAnnotation<Operation>() ?: return
    summary = operation.summary
    description = operation.description

    operation.tags.forEach(::tag)

    parameters {
        kFunction.parameters.forEach { kParameter ->
            when {
                kParameter.hasAnnotation<QueryParam>() -> {
                    val queryParam = kParameter.findAnnotation<QueryParam>()!!

                    query(queryParam.name) {
                        required = queryParam.required
                        schema = buildSchema(kParameter.type.withNullability(!queryParam.required))
                    }
                }

                kParameter.hasAnnotation<ModelAttribute>() -> {
                    val modelClass = kParameter.type.classifier as? KClass<*>

                    modelClass?.primaryConstructor?.parameters?.forEach { property ->
                        val name = property.name ?: return@forEach
                        val required = !property.isOptional && !property.type.isMarkedNullable

                        query(name) {
                            this.required = required
                            schema = buildSchema(property.type.withNullability(!required))
                        }
                    }
                }

                kParameter.hasAnnotation<PathParam>() -> {
                    val pathParam = kParameter.findAnnotation<PathParam>()!!

                    path(pathParam.name) {
                        required = true
                        schema = buildSchema(kParameter.type.withNullability(!pathParam.required))
                    }
                }

                kParameter.hasAnnotation<HttpHeader>() -> {
                    val header = kParameter.findAnnotation<HttpHeader>()!!

                    header(header.name) {
                        required = header.required
                        schema = buildSchema(kParameter.type.withNullability(!header.required))
                    }
                }
            }
        }
    }

    if (kFunction.parameters.any { it.hasAnnotation<RequestBody>() }) {
        val kParameter = kFunction.parameters.first { it.hasAnnotation<RequestBody>() }
        val requestBody = kParameter.findAnnotation<RequestBody>()!!

        requestBody {
            required = requestBody.required
            schema = buildSchema(kParameter.type)
        }
    }

    val responsesContainer = kFunction.findAnnotation<ApiResponses>()
    val individualResponses = kFunction.annotations.filterIsInstance<ApiResponse>()
    val allResponses = (responsesContainer?.value ?: emptyArray()) + individualResponses

    responses {
        allResponses.forEach { response ->
            val httpStatusCode = HttpStatusCode.fromValue(response.status)

            httpStatusCode {
                description = response.description

                val kType = if (response.typeArguments.isEmpty()) {
                    response.responseType.starProjectedType
                } else {
                    response.responseType.createType(
                        response.typeArguments.map {
                            KTypeProjection.invariant(it.starProjectedType)
                        }
                    )
                }

                schema = buildSchema(kType)
            }
        }

        if (securityRequirement is RouteSecurityRequirement.Protected)
            describeSecurityResponses(securityRequirement, allResponses)
    }
}

/**
 * Adds default OpenAPI 401 and 403 responses for protected operations unless already declared.
 *
 * @param requirement resolved protection requirements for the route.
 * @param declaredResponses explicit `@ApiResponse` declarations already present on the method.
 */
private fun Responses.Builder.describeSecurityResponses(
    requirement: RouteSecurityRequirement.Protected,
    declaredResponses: Array<ApiResponse>
) {
    val declaredStatuses = declaredResponses.mapTo(mutableSetOf(), ApiResponse::status)
    if (!requirement.optional && HttpStatusCode.Unauthorized.value !in declaredStatuses) {
        HttpStatusCode.Unauthorized {
            description = "Authentication required"
            schema = buildSchema(ErrorMessageDto::class.starProjectedType)
        }
    }
    val hasConstraints = requirement.roles.isNotEmpty() || requirement.scopes.isNotEmpty()
    if (hasConstraints && HttpStatusCode.Forbidden.value !in declaredStatuses) {
        HttpStatusCode.Forbidden {
            description = "Access denied"
            schema = buildSchema(ErrorMessageDto::class.starProjectedType)
        }
    }
}

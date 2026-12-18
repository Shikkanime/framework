package fr.shikkanime.ktor

import fr.shikkanime.ktor.security.Public

/**
 * Built-in UP controller exposing `GET /health` and returning `OK` for consumers of [configureDefaultModules].
 */
@Public
@RestController("/health")
class HealthController : IController {
    /**
     * Returns a plain health status string for liveness probes.
     *
     * @return `"OK"` when the service is running.
     */
    @Operation(summary = "Health check", description = "Returns OK when the service is UP")
    @ApiResponses([ApiResponse(status = 200, description = "Service is UP", responseType = String::class)])
    @GetMapping
    fun healthCheck(): String =
        "OK"
}

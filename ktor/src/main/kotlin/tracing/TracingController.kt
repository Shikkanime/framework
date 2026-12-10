package fr.shikkanime.ktor.tracing

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.ktor.ApiResponse
import fr.shikkanime.ktor.ApiResponses
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.ModelAttribute
import fr.shikkanime.ktor.Operation
import fr.shikkanime.ktor.PathParam
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.Valid
import fr.shikkanime.ktor.dtos.ErrorMessageDto
import fr.shikkanime.ktor.dtos.MessageDto
import fr.shikkanime.ktor.pagination.PageDto
import fr.shikkanime.ktor.pagination.toDto
import fr.shikkanime.validator.Max
import fr.shikkanime.validator.Min

/**
 * Query parameters accepted by the trace listing endpoint, bound and validated by the framework.
 *
 * @property page one-based page index.
 * @property size maximum number of traces returned per page.
 * @property service optional exact service name filter.
 * @property errorsOnly when `true`, limits results to traces containing an error or 5xx status.
 * @property correlationId optional correlation token filter.
 * @property minDurationMs optional minimum trace duration in milliseconds.
 */
data class TraceQuery(
    @Min(PageRequest.MIN_PAGE) val page: Int = PageRequest.DEFAULT_PAGE,
    @Min(PageRequest.MIN_SIZE) @Max(PageRequest.MAX_SIZE) val size: Int = PageRequest.DEFAULT_SIZE,
    val service: String? = null,
    val errorsOnly: Boolean = false,
    val correlationId: String? = null,
    @Min(0) val minDurationMs: Long? = null
) {
    /**
     * Converts pagination bounds to [PageRequest].
     *
     * @return validated [PageRequest].
     */
    fun toPageRequest(): PageRequest =
        PageRequest(page, size)

    /**
     * Converts filter fields to [TraceFilter].
     *
     * @return [TraceFilter] populated from this query.
     */
    fun toFilter(): TraceFilter =
        TraceFilter(
            service = service?.takeIf(String::isNotBlank),
            errorsOnly = errorsOnly,
            correlationId = correlationId?.takeIf(String::isNotBlank),
            minDurationMs = minDurationMs
        )
}

/**
 * Opt-in read controller exposing paginated trace summaries and per-trace span details.
 *
 * Registered via `Route.configureTracingRoutes(reader, path)` so consumers can mount it cleanly
 * alongside Swagger or inside future authenticated routing blocks.
 */
@Suppress("unused")
@RestController("")
internal class TracingController(
    private val reader: SpanReader
) : IController {
    @Operation(
        summary = "List recorded traces",
        description = "Returns a paginated list of recorded distributed traces ordered newest-first.",
        tags = ["Tracing"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "Page of matching traces",
            responseType = PageDto::class,
            typeArguments = [TraceSummaryDto::class]
        ),
        ApiResponse(
            status = 400,
            description = "Invalid query parameters",
            responseType = ErrorMessageDto::class
        )
    ])
    @GetMapping
    suspend fun findTraces(
        @Valid @ModelAttribute query: TraceQuery
    ): ResponseEntity<PageDto<TraceSummaryDto>> {
        val page = reader.findTraces(query.toPageRequest(), query.toFilter())
        return ResponseEntity.ok(page.toDto { it })
    }

    @Operation(
        summary = "Get trace by identifier",
        description = "Returns every recorded span belonging to the given W3C trace identifier.",
        tags = ["Tracing"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "Trace found",
            responseType = TraceDetailDto::class
        ),
        ApiResponse(
            status = 400,
            description = "Invalid trace identifier",
            responseType = ErrorMessageDto::class
        ),
        ApiResponse(
            status = 404,
            description = "Trace not found",
            responseType = ErrorMessageDto::class
        )
    ])
    @GetMapping("/{traceId}")
    suspend fun findTraceById(
        @PathParam("traceId") traceId: String
    ): ResponseEntity<Any> {
        if (!TraceContext.isValidTraceId(traceId))
            return ResponseEntity.badRequest(
                MessageDto.error("Parameter 'traceId' must be 32 non-zero lowercase hex chars")
            )

        val detail = reader.findByTraceId(traceId)
            ?: return ResponseEntity.notFound(MessageDto.error("Trace not found"))

        return ResponseEntity.ok(detail)
    }
}

package fr.shikkanime.ktor.tracing.controllers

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
import fr.shikkanime.ktor.tracing.SpanReader
import fr.shikkanime.ktor.tracing.TraceContext
import fr.shikkanime.ktor.tracing.dtos.TraceDetailDto
import fr.shikkanime.ktor.tracing.dtos.TraceQuery
import fr.shikkanime.ktor.tracing.dtos.TraceSummaryDto

/**
 * Opt-in read controller exposing paginated trace summaries and per-trace span details.
 */
@Suppress("unused")
@RestController("")
internal class TracingController(
    private val reader: SpanReader
) : IController {
    /**
     * Lists recorded distributed traces matching the validated pagination and filter parameters.
     *
     * @param query validated pagination bounds and trace filters.
     * @return an HTTP 200 [ResponseEntity] containing a [PageDto] of [TraceSummaryDto].
     */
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
        // Query the span reader for a filtered, newest-first page of trace summaries
        val page = reader.findTraces(query.toPageRequest(), query.toFilter())
        return ResponseEntity.ok(page.toDto())
    }

    /**
     * Retrieves the full span timeline of the distributed trace identified by [traceId].
     *
     * @param traceId 32-character lowercase hexadecimal W3C trace identifier.
     * @return HTTP 200 with [TraceDetailDto], HTTP 400 if malformed, or HTTP 404 when absent.
     */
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

        // Load all spans recorded for this trace identifier
        val detail = reader.findByTraceId(traceId)
            ?: return ResponseEntity.notFound(MessageDto.error("Trace not found"))

        return ResponseEntity.ok(detail)
    }
}

package fr.shikkanime.monitoring.controllers

import fr.shikkanime.ktor.ApiResponse
import fr.shikkanime.ktor.ApiResponses
import fr.shikkanime.ktor.GetMapping
import fr.shikkanime.ktor.IController
import fr.shikkanime.ktor.ModelAttribute
import fr.shikkanime.ktor.Operation
import fr.shikkanime.ktor.QueryParam
import fr.shikkanime.ktor.ResponseEntity
import fr.shikkanime.ktor.RestController
import fr.shikkanime.ktor.Valid
import fr.shikkanime.ktor.dtos.ErrorMessageDto
import fr.shikkanime.ktor.pagination.PageDto
import fr.shikkanime.ktor.pagination.toDto
import fr.shikkanime.monitoring.MonitoringReader
import fr.shikkanime.monitoring.dtos.MonitoringOverviewDto
import fr.shikkanime.monitoring.dtos.MonitoringQuery
import fr.shikkanime.monitoring.dtos.RouteStatsDto
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot

/**
 * Opt-in JSON monitoring endpoints exposing overview, route percentiles, request history, and
 * live system metrics for custom dashboards and collectors.
 */
@Suppress("unused")
@RestController("")
internal class MonitoringController(
    private val reader: MonitoringReader
) : IController {
    /**
     * Returns aggregated HTTP statistics, top slow routes, and current JVM/system health.
     *
     * @param service optional service name filter.
     * @return HTTP 200 [ResponseEntity] containing [MonitoringOverviewDto].
     */
    @Operation(
        summary = "Get service monitoring overview",
        description = "Returns aggregated request latency percentiles, error rate, DB stats, and system health.",
        tags = ["Monitoring"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "Monitoring overview",
            responseType = MonitoringOverviewDto::class
        )
    ])
    @GetMapping("/overview")
    suspend fun overview(
        @QueryParam("service", required = false) service: String?
    ): ResponseEntity<MonitoringOverviewDto> =
        ResponseEntity.ok(reader.getOverview(service?.takeIf(String::isNotBlank)))

    /**
     * Returns aggregated metrics per matched route template sorted by p95 latency.
     *
     * @param service optional service name filter.
     * @return HTTP 200 [ResponseEntity] containing a list of [RouteStatsDto].
     */
    @Operation(
        summary = "Get per-route statistics",
        description = "Returns latency percentiles, sizes, CPU, allocations, and SQL stats per route.",
        tags = ["Monitoring"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "Per-route statistics",
            responseType = List::class,
            typeArguments = [RouteStatsDto::class]
        )
    ])
    @GetMapping("/routes")
    suspend fun routes(
        @QueryParam("service", required = false) service: String?
    ): ResponseEntity<List<RouteStatsDto>> =
        ResponseEntity.ok(reader.getRouteStats(service?.takeIf(String::isNotBlank)))

    /**
     * Lists recorded HTTP request metrics matching the validated pagination and filter parameters.
     *
     * @param query validated pagination and filter criteria.
     * @return HTTP 200 [ResponseEntity] containing a [PageDto] of [HttpRequestMetric].
     */
    @Operation(
        summary = "List recorded HTTP request metrics",
        description = "Returns paginated HTTP request telemetry records ordered newest-first.",
        tags = ["Monitoring"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "Page of matching request metrics",
            responseType = PageDto::class,
            typeArguments = [HttpRequestMetric::class]
        ),
        ApiResponse(
            status = 400,
            description = "Invalid query parameters",
            responseType = ErrorMessageDto::class
        )
    ])
    @GetMapping("/requests")
    suspend fun requests(
        @Valid @ModelAttribute query: MonitoringQuery
    ): ResponseEntity<PageDto<HttpRequestMetric>> {
        val page = reader.findRequests(query.toPageRequest(), query.toFilter())
        return ResponseEntity.ok(page.toDto())
    }

    /**
     * Returns the live JVM, host CPU, database pool, and cache bucket snapshot.
     *
     * @return HTTP 200 [ResponseEntity] containing [SystemMetricsSnapshot].
     */
    @Operation(
        summary = "Get live system metrics",
        description = "Returns current JVM heap, CPU load, threads, GC, DB pools, and cache bucket stats.",
        tags = ["Monitoring"]
    )
    @ApiResponses([
        ApiResponse(
            status = 200,
            description = "System metrics snapshot",
            responseType = SystemMetricsSnapshot::class
        )
    ])
    @GetMapping("/system")
    suspend fun system(): ResponseEntity<SystemMetricsSnapshot> =
        ResponseEntity.ok(reader.getSystemSnapshot())
}

package fr.shikkanime.monitoring.controllers

import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.ktor.defaultJson
import fr.shikkanime.ktor.dtos.ErrorMessageDto
import fr.shikkanime.ktor.pagination.PageDto
import fr.shikkanime.monitoring.MonitoringConfig
import fr.shikkanime.monitoring.configureMonitoring
import fr.shikkanime.monitoring.configureMonitoringRoutes
import fr.shikkanime.monitoring.dtos.MonitoringOverviewDto
import fr.shikkanime.monitoring.dtos.RouteStatsDto
import fr.shikkanime.monitoring.impl.InMemoryMonitoringStore
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.SystemMetricsSnapshot
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class MonitoringControllerTest {

    @Nested
    @DisplayName("tests for Route.configureMonitoringRoutes endpoints and self-exclusion")
    inner class MonitoringEndpointsTests {

        @Test
        @DisplayName("should serve monitoring endpoints and skip self-recording")
        fun `should serve monitoring endpoints and skip self-recording`() =
            testApplication {
                // Given
                val store = InMemoryMonitoringStore()
                application {
                    configureDefaultModules()
                    configureMonitoring(MonitoringConfig(service = "api", exporter = store))
                    routing {
                        configureMonitoringRoutes(store, path = "/internal/monitoring")
                        get("/v1/ping") {
                            call.respondText("pong")
                        }
                    }
                }

                val jsonClient = createClient {
                    install(ContentNegotiation) {
                        json(defaultJson)
                    }
                }

                // When
                val pingResponse = jsonClient.get("/v1/ping")
                val overviewResponse = jsonClient.get("/internal/monitoring/overview")
                val routesResponse = jsonClient.get("/internal/monitoring/routes")
                val requestsResponse = jsonClient.get("/internal/monitoring/requests?page=1&size=10")
                val systemResponse = jsonClient.get("/internal/monitoring/system")
                val invalidQueryResponse = jsonClient.get("/internal/monitoring/requests?page=0")

                // Then
                assertEquals(HttpStatusCode.OK, pingResponse.status)
                assertEquals(HttpStatusCode.OK, overviewResponse.status)
                assertEquals(HttpStatusCode.OK, routesResponse.status)
                assertEquals(HttpStatusCode.OK, requestsResponse.status)
                assertEquals(HttpStatusCode.OK, systemResponse.status)
                assertEquals(HttpStatusCode.BadRequest, invalidQueryResponse.status)

                val overview = overviewResponse.body<MonitoringOverviewDto>()
                assertEquals(1L, overview.totalRequests)

                val routeStats = routesResponse.body<List<RouteStatsDto>>()
                assertEquals("/v1/ping", routeStats.single().route)

                val page = requestsResponse.body<PageDto<HttpRequestMetric>>()
                assertEquals(1L, page.totalElements)

                val system = systemResponse.body<SystemMetricsSnapshot>()
                assertTrue(system.heapUsedBytes > 0L)

                val invalidMsg = invalidQueryResponse.body<ErrorMessageDto>()
                assertTrue(invalidMsg.message.isNotBlank())

                // Reads under /internal/monitoring must never pollute recorded requests.
                assertEquals(1, store.snapshot().size)
            }
    }
}

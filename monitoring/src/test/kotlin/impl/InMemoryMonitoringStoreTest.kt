package fr.shikkanime.monitoring.impl

import fr.shikkanime.core.pagination.PageRequest
import fr.shikkanime.monitoring.models.HttpRequestMetric
import fr.shikkanime.monitoring.models.MonitoringFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class InMemoryMonitoringStoreTest {

    private fun metric(
        service: String = "api",
        method: String = "GET",
        route: String = "/v1/animes/{id}",
        timestamp: String = "2026-12-16T10:00:00Z",
        durationMs: Long = 10L,
        statusCode: Int? = 200,
        errorType: String? = null,
        dbQueryCount: Int = 1,
        cpuTimeNanos: Long? = 1_000_000L,
        allocatedBytes: Long? = 2_048L,
        slow: Boolean = false,
        nPlusOneSuspected: Boolean = false
    ): HttpRequestMetric =
        HttpRequestMetric(
            service = service,
            environment = "test",
            timestamp = timestamp,
            method = method,
            route = route,
            statusCode = statusCode,
            durationMs = durationMs,
            durationNanos = durationMs * 1_000_000L,
            requestBytes = 64L,
            responseBytes = 256L,
            cpuTimeNanos = cpuTimeNanos,
            allocatedBytes = allocatedBytes,
            dbQueryCount = dbQueryCount,
            dbDurationMs = 2L,
            dbTransactionCount = 1,
            errorType = errorType,
            slow = slow,
            nPlusOneSuspected = nPlusOneSuspected
        )

    @Nested
    @DisplayName("tests for ring-buffer storage, percentiles, filtering, and overview")
    inner class StoreAndAggregationTests {

        @Test
        @DisplayName("should compute route percentiles, overview totals, and filtered pagination")
        suspend fun `should compute route percentiles, overview totals, and filtered pagination`() {
            // Given
            val store = InMemoryMonitoringStore(maxRecords = 100)
            listOf(10L, 20L, 30L, 40L, 1_200L)
                .forEachIndexed { idx, duration ->
                    store.exportRequest(
                        metric(
                            timestamp = "2026-12-16T10:00:0${idx}Z",
                            durationMs = duration,
                            statusCode = if (duration >= 1_000L)
                                500
                            else
                                200,
                            errorType = if (duration >= 1_000L)
                                "TimeoutException"
                            else
                                null,
                            dbQueryCount = if (duration >= 1_000L)
                                20
                            else
                                2,
                            slow = duration >= 1_000L,
                            nPlusOneSuspected = duration >= 1_000L
                        )
                    )
                }

            // When
            val overview = store.getOverview()
            val routes = store.getRouteStats()
            val slowPage = store.findRequests(
                PageRequest(1, 10),
                MonitoringFilter(onlyErrors = true, onlyNPlusOne = true)
            )

            // Then
            assertEquals(5L, overview.totalRequests)
            assertEquals(1L, overview.errorCount)
            assertEquals(1L, overview.slowRequestCount)
            assertEquals(1L, overview.nPlusOneCount)
            assertEquals(30L, overview.p50DurationMs)
            assertEquals(1_200L, overview.p95DurationMs)

            val routeStats = routes.single()
            assertEquals("GET", routeStats.method)
            assertEquals("/v1/animes/{id}", routeStats.route)
            assertEquals(20, routeStats.maxDbQueries)
            assertEquals(1_200L, routeStats.maxDurationMs)

            assertEquals(1L, slowPage.totalElements)
            assertEquals("TimeoutException", slowPage.data.single().errorType)
        }

        @Test
        @DisplayName("should evict oldest metrics in FIFO order when capacity is reached")
        fun `should evict oldest metrics in FIFO order when capacity is reached`() {
            // Given
            val store = InMemoryMonitoringStore(maxRecords = 2)

            // When
            store.exportRequest(metric(route = "/one"))
            store.exportRequest(metric(route = "/two"))
            store.exportRequest(metric(route = "/three"))

            // Then
            assertEquals(
                listOf("/two", "/three"),
                store.snapshot()
                    .map(HttpRequestMetric::route)
            )
            store.clear()
            assertTrue(
                store.snapshot()
                    .isEmpty()
            )
        }
    }
}

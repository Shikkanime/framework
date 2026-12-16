package fr.shikkanime.core.telemetry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class TelemetrySpiTest {

    @Nested
    @DisplayName("tests for RequestTelemetry counter accumulation")
    inner class RequestTelemetryTests {

        @Test
        @DisplayName("should accumulate request, resource, database, and cache counters accurately")
        fun `should accumulate request, resource, database, and cache counters accurately`() {
            // Given
            val telemetry = RequestTelemetry()

            // When
            telemetry.setRequestBytes(100L)
            telemetry.recordRequestBytes(50L)
            telemetry.recordRequestBytes(-10L)
            telemetry.recordResponseBytes(512L)
            telemetry.addCpuTimeNanos(1_500_000L)
            telemetry.addAllocatedBytes(4_096L)
            telemetry.recordDbQuery(200_000L)
            telemetry.recordDbQuery(300_000L)
            telemetry.recordDbTransaction(rolledBack = false)
            telemetry.recordDbTransaction(rolledBack = true)
            telemetry.recordCacheL1Hit()
            telemetry.recordCacheL2Hit()
            telemetry.recordCacheMiss()

            val snapshot = telemetry.snapshot()

            // Then
            assertEquals(150L, snapshot.requestBytes)
            assertEquals(512L, snapshot.responseBytes)
            assertEquals(1_500_000L, snapshot.cpuTimeNanos)
            assertEquals(4_096L, snapshot.allocatedBytes)
            assertEquals(2, snapshot.dbQueryCount)
            assertEquals(500_000L, snapshot.dbDurationNanos)
            assertEquals(2, snapshot.dbTransactionCount)
            assertEquals(1, snapshot.dbRollbackCount)
            assertEquals(1, snapshot.cacheL1Hits)
            assertEquals(1, snapshot.cacheL2Hits)
            assertEquals(1, snapshot.cacheMisses)
        }
    }

    @Nested
    @DisplayName("tests for TelemetryContextHolder and TelemetryRegistry")
    inner class HolderAndRegistryTests {

        @Test
        @DisplayName("should bind and restore nested RequestTelemetry cleanly on the current thread")
        fun `should bind and restore nested RequestTelemetry cleanly on the current thread`() {
            // Given
            assertNull(TelemetryContextHolder.current())
            val outer = RequestTelemetry()
            val inner = RequestTelemetry()

            // When / Then
            TelemetryContextHolder.withTelemetry(outer) {
                assertSame(outer, TelemetryContextHolder.current())
                TelemetryContextHolder.withTelemetry(inner) {
                    assertSame(inner, TelemetryContextHolder.current())
                }
                assertSame(outer, TelemetryContextHolder.current())
            }

            assertNull(TelemetryContextHolder.current())
        }

        @Test
        @DisplayName("should manage database pool providers and global cache bucket snapshots")
        fun `should manage database pool providers and global cache bucket snapshots`() {
            // Given
            TelemetryRegistry.resetCacheCounters()
            val provider = DatabasePoolMetricsProvider {
                DatabasePoolSnapshot(
                    poolName = "test-pool",
                    activeConnections = 1,
                    idleConnections = 4,
                    totalConnections = 5,
                    threadsAwaitingConnection = 0,
                    maxPoolSize = 10
                )
            }

            // When
            TelemetryRegistry.registerDatabasePool(provider)
            TelemetryRegistry.recordCacheEvent("animes", CacheOutcome.L1_HIT)
            TelemetryRegistry.recordCacheEvent("animes", CacheOutcome.L2_HIT)
            TelemetryRegistry.recordCacheEvent("animes", CacheOutcome.MISS)

            try {
                // Then
                val pools = TelemetryRegistry.snapshotDatabasePools()
                assertEquals(1, pools.count { it.poolName == "test-pool" })

                val buckets = TelemetryRegistry.snapshotCacheBuckets()
                assertEquals(
                    listOf(CacheBucketSnapshot(bucket = "animes", l1Hits = 1L, l2Hits = 1L, misses = 1L)),
                    buckets
                )
            } finally {
                TelemetryRegistry.unregisterDatabasePool(provider)
            }

            assertEquals(
                0,
                TelemetryRegistry.snapshotDatabasePools()
                    .count { it.poolName == "test-pool" }
            )
        }
    }
}

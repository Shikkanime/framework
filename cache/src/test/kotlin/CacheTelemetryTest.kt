package fr.shikkanime.cache

import fr.shikkanime.cache.builders.ValkeyWrapperMockKBuilder
import fr.shikkanime.core.telemetry.RequestTelemetry
import fr.shikkanime.core.telemetry.TelemetryContextHolder
import fr.shikkanime.core.telemetry.TelemetryRegistry
import io.mockk.coEvery
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

class CacheTelemetryTest {

    @Serializable
    private data class CachedEntry(val id: Int, val name: String)

    @Nested
    @DisplayName("tests for cache hit and miss telemetry hooks")
    inner class CacheTelemetryHookTests {

        @Test
        @DisplayName("should record L1 hits, L2 hits, and misses in RequestTelemetry and TelemetryRegistry")
        suspend fun `should record L1 hits, L2 hits, and misses in RequestTelemetry and TelemetryRegistry`() {
            // Given
            TelemetryRegistry.resetCacheCounters()
            val l1Cache = L1Cache()
            val valkeyWrapper = ValkeyWrapperMockKBuilder { relaxed = true }
                .build()
            val codec = BinaryCodec()
            val cache = Cache(l1 = l1Cache, valkeyWrapper = valkeyWrapper, codec = codec)
            val telemetry = RequestTelemetry()
            val bucket = "telemetry-animes"
            val l2Entry = CachedEntry(2, "Two")
            val l2Bytes = codec.encode(l2Entry, CachedEntry.serializer())

            l1Cache.put("ver:$bucket", 0L)
            l1Cache.put("$bucket:0:1", CachedEntry(1, "One"))
            coEvery { valkeyWrapper.get("$bucket:0:2") } returns l2Bytes
            coEvery { valkeyWrapper.get("$bucket:0:3") } returns null

            // When
            val previous = TelemetryContextHolder.set(telemetry)
            try {
                cache.get<CachedEntry>(bucket, "1", 5.minutes) { error("unused") }
                cache.get<CachedEntry>(bucket, "2", 5.minutes) { error("unused") }
                cache.get<CachedEntry>(bucket, "3", 5.minutes) { CachedEntry(3, "Three") }
            } finally {
                TelemetryContextHolder.restore(previous)
            }

            // Then
            val snapshot = telemetry.snapshot()
            assertEquals(1, snapshot.cacheL1Hits)
            assertEquals(1, snapshot.cacheL2Hits)
            assertEquals(1, snapshot.cacheMisses)

            val bucketStats = TelemetryRegistry.snapshotCacheBuckets()
                .single { it.bucket == bucket }
            assertEquals(1L, bucketStats.l1Hits)
            assertEquals(1L, bucketStats.l2Hits)
            assertEquals(1L, bucketStats.misses)
        }
    }
}

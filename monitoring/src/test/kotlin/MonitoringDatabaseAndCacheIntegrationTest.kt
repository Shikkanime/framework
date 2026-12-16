package fr.shikkanime.monitoring

import fr.shikkanime.cache.BinaryCodec
import fr.shikkanime.cache.Cache
import fr.shikkanime.cache.L1Cache
import fr.shikkanime.cache.ValkeyWrapper
import fr.shikkanime.core.telemetry.TelemetryRegistry
import fr.shikkanime.exposed.DatabaseWrapper
import fr.shikkanime.exposed.Transactional
import fr.shikkanime.exposed.TransactionalProxy
import fr.shikkanime.ktor.configureDefaultModules
import fr.shikkanime.monitoring.impl.InMemoryMonitoringStore
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class MonitoringDatabaseAndCacheIntegrationTest {

    private object MonitoringItems : IntIdTable("monitoring_integration_items") {
        val code = varchar("code", 64)
    }

    @Serializable
    private data class CachedSummary(val count: Int)

    interface ItemRepository {
        @Transactional
        fun insertBatchAndCount(): Int

        @Transactional
        fun insertAndFail()
    }

    class ItemRepositoryImpl : ItemRepository {
        override fun insertBatchAndCount(): Int {
            repeat(4) { index ->
                MonitoringItems.insert { it[code] = "k-$index" }
            }
            return MonitoringItems.selectAll()
                .toList()
                .size
        }

        override fun insertAndFail() {
            MonitoringItems.insert { it[code] = "bad" }
            throw IllegalArgumentException("rollback")
        }
    }

    @Nested
    @DisplayName("tests for per-request database and cache telemetry inside Ktor")
    inner class DatabaseAndCacheIntegrationTests {

        @Test
        @DisplayName("should correlate SQL queries, rollbacks, N+1 detection, and cache hits per HTTP call")
        fun `should correlate SQL queries, rollbacks, N+1 detection, and cache hits per HTTP call`() =
            testApplication {
                // Given
                TelemetryRegistry.resetCacheCounters()
                val wrapper = DatabaseWrapper(
                    jdbcUrl = "jdbc:h2:mem:mon_${UUID.randomUUID()};DB_CLOSE_DELAY=-1",
                    driverClassName = "org.h2.Driver",
                    maximumPoolSize = 3
                )
                wrapper.addTables(MonitoringItems)
                wrapper.connect()
                wrapper.initializeSchema()

                val repository = TransactionalProxy(
                    ItemRepositoryImpl(),
                    ItemRepository::class.java
                )
                    .create()

                val l1 = L1Cache()
                val valkey = object : ValkeyWrapper {
                    override suspend fun get(key: String): ByteArray? =
                        null

                    override suspend fun set(key: String, value: ByteArray, ttl: Duration) {
                        // In-memory L1 is sufficient for integration assertions.
                    }

                    override suspend fun incr(key: String): Long =
                        1L
                }
                val cache = Cache(l1 = l1, valkeyWrapper = valkey, codec = BinaryCodec())
                val store = InMemoryMonitoringStore()

                try {
                    application {
                        configureDefaultModules()
                        configureMonitoring(
                            MonitoringConfig(
                                service = "api",
                                exporter = store,
                                maxDbQueriesWarning = 3
                            )
                        )
                        routing {
                            get("/v1/heavy-db") {
                                cache.get<CachedSummary>("items", "summary", 5.minutes) {
                                    CachedSummary(repository.insertBatchAndCount())
                                }
                                // Second call hits L1 cache without running any extra SQL query.
                                val cached = cache.get<CachedSummary>("items", "summary", 5.minutes) {
                                    CachedSummary(0)
                                }
                                call.respondText("count=${cached.count}")
                            }

                            get("/v1/rollback") {
                                runCatching { repository.insertAndFail() }
                                call.respondText("rolled-back")
                            }
                        }
                    }

                    // When
                    val heavy = client.get("/v1/heavy-db")
                    val rollback = client.get("/v1/rollback")
                    val system = store.getSystemSnapshot()

                    // Then
                    assertEquals(HttpStatusCode.OK, heavy.status)
                    assertEquals("count=4", heavy.bodyAsText())
                    assertEquals(HttpStatusCode.OK, rollback.status)

                    val metrics = store.snapshot()
                    assertEquals(2, metrics.size)

                    val heavyMetric = metrics[0]
                    assertEquals(5, heavyMetric.dbQueryCount)
                    assertEquals(1, heavyMetric.dbTransactionCount)
                    assertEquals(0, heavyMetric.dbRollbackCount)
                    assertTrue(heavyMetric.nPlusOneSuspected)
                    assertEquals(1, heavyMetric.cacheMisses)
                    assertEquals(1, heavyMetric.cacheL1Hits)

                    val rollbackMetric = metrics[1]
                    assertEquals(1, rollbackMetric.dbQueryCount)
                    assertEquals(1, rollbackMetric.dbTransactionCount)
                    assertEquals(1, rollbackMetric.dbRollbackCount)
                    assertFalse(rollbackMetric.nPlusOneSuspected)

                    assertTrue(system.databasePools.any { it.maxPoolSize == 3 })
                    assertTrue(system.cacheBuckets.any { it.bucket == "items" && it.l1Hits == 1L })
                } finally {
                    wrapper.close()
                }
            }
    }
}

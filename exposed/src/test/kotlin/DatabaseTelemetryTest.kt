package fr.shikkanime.exposed

import fr.shikkanime.core.telemetry.RequestTelemetry
import fr.shikkanime.core.telemetry.TelemetryContextHolder
import fr.shikkanime.core.telemetry.TelemetryRegistry
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.UUID

class DatabaseTelemetryTest {

    private object SampleItems : IntIdTable("sample_telemetry_items") {
        val label = varchar("label", 64)
    }

    @Nested
    @DisplayName("tests for Exposed statement telemetry and Hikari pool registration")
    inner class TelemetryHooksTests {

        @Test
        @DisplayName("should count SQL queries, transactions, rollbacks, and register pool snapshot")
        fun `should count SQL queries, transactions, rollbacks, and register pool snapshot`() {
            // Given
            val dbName = "telemetry_${UUID.randomUUID()}"
            val wrapper = DatabaseWrapper(
                jdbcUrl = "jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1",
                driverClassName = "org.h2.Driver",
                maximumPoolSize = 4
            )
            wrapper.addTables(SampleItems)
            wrapper.connect()

            try {
                wrapper.initializeSchema()
                val telemetry = RequestTelemetry()

                // When
                TelemetryContextHolder.withTelemetry(telemetry) {
                    wrapper.inTransaction {
                        SampleItems.insert { it[label] = "alpha" }
                        SampleItems.selectAll()
                            .toList()
                    }

                    assertThrows(IllegalStateException::class.java) {
                        wrapper.inTransaction {
                            SampleItems.insert { it[label] = "rolled-back" }
                            throw IllegalStateException("force rollback")
                        }
                    }
                }

                val snapshot = telemetry.snapshot()
                val pools = TelemetryRegistry.snapshotDatabasePools()

                // Then
                assertEquals(3, snapshot.dbQueryCount)
                assertTrue(snapshot.dbDurationNanos >= 0L)
                assertEquals(2, snapshot.dbTransactionCount)
                assertEquals(1, snapshot.dbRollbackCount)
                assertTrue(pools.any { it.maxPoolSize == 4 })
            } finally {
                wrapper.close()
            }
        }
    }
}

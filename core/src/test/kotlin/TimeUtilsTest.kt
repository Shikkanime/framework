package fr.shikkanime.core

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

class TimeUtilsTest {

    @Nested
    @DisplayName("tests for TimeUtils.now")
    inner class NowTests {

        @Test
        @DisplayName("should return current UTC timestamp close to system clock")
        fun `should return current UTC timestamp close to system clock`() {
            // Given
            val before = Clock.System.now()

            // When
            val now = TimeUtils.now()
            val after = Clock.System.now()

            // Then
            val instant = now.toInstant(TimeZone.UTC)
            assertTrue(instant >= before - 1.minutes)
            assertTrue(instant <= after + 1.minutes)
        }
    }
}

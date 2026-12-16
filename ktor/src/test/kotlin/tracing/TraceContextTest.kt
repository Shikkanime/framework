package fr.shikkanime.ktor.tracing

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class TraceContextTest {

    @Nested
    @DisplayName("tests for root context generation and W3C formatting")
    inner class RootGenerationTests {

        @Test
        @DisplayName("should generate valid non-zero lowercase hex identifiers for root context")
        fun `should generate valid non-zero lowercase hex identifiers for root context`() {
            // Given / When
            val context = TraceContext.createRoot()

            // Then
            assertTrue(TraceContext.isValidTraceId(context.traceId))
            assertTrue(TraceContext.isValidSpanId(context.spanId))
            assertNull(context.parentSpanId)
            assertTrue(context.sampled)
            assertEquals("00-${context.traceId}-${context.spanId}-01", context.toTraceParent())
        }

        @Test
        @DisplayName("should format unsampled flag as 00 in traceparent")
        fun `should format unsampled flag as 00 in traceparent`() {
            // Given
            val context = TraceContext.createRoot(sampled = false)

            // When
            val header = context.toTraceParent()

            // Then
            assertFalse(context.sampled)
            assertTrue(header.endsWith("-00"))
        }
    }

    @Nested
    @DisplayName("tests for W3C traceparent parsing")
    inner class TraceParentParsingTests {

        @Test
        @DisplayName("should preserve traceId, set parentSpanId, and generate a new spanId")
        fun `should preserve traceId, set parentSpanId, and generate a new spanId`() {
            // Given
            val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            val upstreamSpanId = "00f067aa0ba902b7"
            val header = "00-$traceId-$upstreamSpanId-01"

            // When
            val context = TraceContext.fromTraceParent(header, traceState = "congo=t61rcWkgMzE")

            // Then
            assertEquals(traceId, context.traceId)
            assertEquals(upstreamSpanId, context.parentSpanId)
            assertNotEquals(upstreamSpanId, context.spanId)
            assertTrue(TraceContext.isValidSpanId(context.spanId))
            assertTrue(context.sampled)
            assertEquals("congo=t61rcWkgMzE", context.traceState)
        }

        @Test
        @DisplayName("should normalize uppercase hex characters and parse unsampled flag")
        fun `should normalize uppercase hex characters and parse unsampled flag`() {
            // Given
            val traceId = "4BF92F3577B34DA6A3CE929D0E0E4736"
            val upstreamSpanId = "00F067AA0BA902B7"
            val header = "  00-$traceId-$upstreamSpanId-02  "

            // When
            val context = TraceContext.fromTraceParent(header)

            // Then
            assertEquals(traceId.lowercase(), context.traceId)
            assertEquals(upstreamSpanId.lowercase(), context.parentSpanId)
            assertFalse(context.sampled)
        }

        @Test
        @DisplayName("should accept future non-ff versions with trailing fields")
        fun `should accept future non-ff versions with trailing fields`() {
            // Given
            val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            val upstreamSpanId = "00f067aa0ba902b7"
            val header = "01-$traceId-$upstreamSpanId-01-extra"

            // When
            val context = TraceContext.fromTraceParent(header)

            // Then
            assertEquals(traceId, context.traceId)
            assertEquals(upstreamSpanId, context.parentSpanId)
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "",
                "   ",
                "invalid",
                "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra",
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
                "00-4bf92f35-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e473g-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-1"
            ]
        )
        @DisplayName("should fall back to a fresh root context when traceparent is malformed")
        fun `should fall back to a fresh root context when traceparent is malformed`(
            malformed: String
        ) {
            // Given / When
            val context = TraceContext.fromTraceParent(malformed, defaultSampled = false)

            // Then
            assertNull(context.parentSpanId)
            assertFalse(context.sampled)
            assertTrue(TraceContext.isValidTraceId(context.traceId))
            assertTrue(TraceContext.isValidSpanId(context.spanId))
        }
    }

    @Nested
    @DisplayName("tests for child span creation, validation, and coroutine propagation")
    inner class PropagationAndValidationTests {

        @Test
        @DisplayName("should derive a child span preserving traceId, traceState, and correlationId")
        fun `should derive a child span preserving traceId, traceState, and correlationId`() {
            // Given
            val parent = TraceContext.createRoot(sampled = true, correlationId = "session_1234")
                .copy(traceState = "vendor=1")

            // When
            val child = parent.newChildSpan()

            // Then
            assertEquals(parent.traceId, child.traceId)
            assertEquals(parent.spanId, child.parentSpanId)
            assertNotEquals(parent.spanId, child.spanId)
            assertEquals("vendor=1", child.traceState)
            assertEquals("session_1234", child.correlationId)
        }

        @Test
        @DisplayName("should reject invalid identifiers in TraceContext constructor")
        fun `should reject invalid identifiers in TraceContext constructor`() {
            // Given / When / Then
            assertThrows(IllegalArgumentException::class.java) {
                TraceContext(
                    traceId = "../etc/passwd",
                    spanId = "00f067aa0ba902b7"
                )
            }
            assertThrows(IllegalArgumentException::class.java) {
                TraceContext(
                    traceId = "4bf92f3577b34da6a3ce929d0e0e4736",
                    spanId = "00f067aa0ba902b7",
                    correlationId = "../bad"
                )
            }
        }

        @Test
        @DisplayName("should drop unsafe tracestate and correlationId while preserving traceparent")
        fun `should drop unsafe tracestate and correlationId while preserving traceparent`() {
            // Given
            val header = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

            // When
            val context = TraceContext.fromTraceParent(
                header = header,
                traceState = "bad\nstate",
                correlationId = "../traversal"
            )

            // Then
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", context.traceId)
            assertNull(context.traceState)
            assertNull(context.correlationId)
        }

        @Test
        @DisplayName("should propagate TraceContext across suspending coroutines")
        suspend fun `should propagate TraceContext across suspending coroutines`() {
            // Given
            val context = TraceContext.createRoot()

            // When
            val observed = withTraceContext(context) {
                coroutineScope {
                    async { currentTraceContext() }
                        .await()
                }
            }

            // Then
            assertEquals(context, observed)
            assertNull(currentTraceContext())
        }
    }
}

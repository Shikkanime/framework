package fr.shikkanime.ktor.tracing

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

const val TRACEPARENT_HEADER: String = "traceparent"
const val TRACESTATE_HEADER: String = "tracestate"

val traceContextAttribute: AttributeKey<TraceContext> = AttributeKey("TraceContext")
val traceErrorAttribute: AttributeKey<String> = AttributeKey("TraceError")
internal val traceRouteAttribute: AttributeKey<String> = AttributeKey("TraceRoute")
internal val traceSkipAttribute: AttributeKey<Boolean> = AttributeKey("TraceSkip")

val ApplicationCall.traceContext: TraceContext?
    get() =
        attributes.getOrNull(traceContextAttribute)

/**
 * Propagates a [TraceContext] across suspending calls via Kotlin's coroutine context.
 */
class TraceContextElement(
    val traceContext: TraceContext
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TraceContextElement>
}

/**
 * Returns the [TraceContext] bound to the current coroutine context, or `null` when absent.
 *
 * @return the active [TraceContext], or `null` outside a traced execution flow.
 */
suspend fun currentTraceContext(): TraceContext? =
    currentCoroutineContext()[TraceContextElement]?.traceContext

/**
 * Executes [block] with [context] bound to the coroutine context.
 *
 * @param context W3C trace context to propagate across suspending child calls.
 * @param block suspending operation executed under [context].
 * @return the result produced by [block].
 */
suspend fun <T> withTraceContext(context: TraceContext, block: suspend () -> T): T =
    withContext(TraceContextElement(context)) {
        block()
    }

/**
 * Immutable W3C Trace Context Level 1 carrier for distributed request correlation.
 *
 * Represents one active span within a distributed trace: `traceId` identifies the end-to-end
 * operation, `spanId` identifies the current local operation, and `parentSpanId` links back to
 * the upstream caller when present.
 */
data class TraceContext(
    val traceId: String,
    val spanId: String,
    val parentSpanId: String? = null,
    val sampled: Boolean = true,
    val traceState: String? = null,
    val correlationId: String? = null
) {
    companion object {
        private data class ParsedTraceParent(
            val traceId: String,
            val parentSpanId: String,
            val sampled: Boolean
        )

        private const val TRACE_ID_BYTES = 16
        private const val SPAN_ID_BYTES = 8
        private const val TRACE_ID_HEX_LENGTH = 32
        private const val SPAN_ID_HEX_LENGTH = 16
        private const val MAX_TRACESTATE_LENGTH = 512

        private val random = SecureRandom()
        private val correlationIdPattern = Regex("^[A-Za-z0-9_-]{8,64}$")
        private val allZeroTraceId = "0".repeat(TRACE_ID_HEX_LENGTH)
        private val allZeroSpanId = "0".repeat(SPAN_ID_HEX_LENGTH)

        /**
         * Checks whether every character in [value] is a lowercase hexadecimal digit.
         *
         * @param value candidate hexadecimal string.
         * @return `true` when every character is in `'0'..'9'` or `'a'..'f'`.
         */
        private fun isLowerHex(value: String): Boolean =
            value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }

        /**
         * Generates a random non-zero lowercase hexadecimal identifier of [byteCount] bytes.
         *
         * @param byteCount number of random bytes to generate.
         * @param allZero all-zero reference string rejected per the W3C specification.
         * @return a non-zero lowercase hexadecimal string.
         */
        private fun generateNonZeroHex(byteCount: Int, allZero: String): String {
            val bytes = ByteArray(byteCount)
            while (true) {
                random.nextBytes(bytes)
                val hex = bytes.joinToString("") { byte -> "%02x".format(byte) }
                if (hex != allZero)
                    return hex
            }
        }

        /**
         * Generates a random non-zero 32-character lowercase hex trace identifier.
         *
         * @return a newly generated W3C trace identifier.
         */
        fun generateTraceId(): String =
            generateNonZeroHex(TRACE_ID_BYTES, allZeroTraceId)

        /**
         * Generates a random non-zero 16-character lowercase hex span identifier.
         *
         * @return a newly generated W3C span identifier.
         */
        fun generateSpanId(): String =
            generateNonZeroHex(SPAN_ID_BYTES, allZeroSpanId)

        /**
         * Validates that [value] is a 32-character lowercase hexadecimal W3C trace identifier and
         * not all zeroes.
         *
         * @param value candidate trace identifier.
         * @return `true` when [value] satisfies W3C Trace Context rules.
         */
        fun isValidTraceId(value: String): Boolean =
            value.length == TRACE_ID_HEX_LENGTH &&
                value != allZeroTraceId &&
                isLowerHex(value)

        /**
         * Validates that [value] is a 16-character lowercase hexadecimal W3C span identifier and not
         * all zeroes.
         *
         * @param value candidate span identifier.
         * @return `true` when [value] satisfies W3C Trace Context rules.
         */
        fun isValidSpanId(value: String): Boolean =
            value.length == SPAN_ID_HEX_LENGTH &&
                value != allZeroSpanId &&
                isLowerHex(value)

        /**
         * Validates that [value] is a safe optional correlation token (`[A-Za-z0-9_-]{8,64}`).
         *
         * @param value candidate correlation identifier.
         * @return `true` when [value] matches the allowed character set and length bounds.
         */
        fun isValidCorrelationId(value: String): Boolean =
            correlationIdPattern.matches(value)

        /**
         * Creates a root [TraceContext] with newly generated identifiers.
         *
         * @param sampled whether the sampled flag (`01`) is enabled on the created trace.
         * @param correlationId optional validated correlation token, ignored when malformed.
         * @return a new root [TraceContext].
         */
        fun createRoot(sampled: Boolean = true, correlationId: String? = null): TraceContext =
            TraceContext(
                traceId = generateTraceId(),
                spanId = generateSpanId(),
                parentSpanId = null,
                sampled = sampled,
                traceState = null,
                correlationId = correlationId?.takeIf(::isValidCorrelationId)
            )

        /**
         * Parses a trimmed W3C `traceparent` header into its validated components.
         *
         * @param trimmed trimmed `traceparent` header string.
         * @return the parsed components, or `null` when invalid under W3C Trace Context rules.
         */
        private fun parseValidTraceParent(trimmed: String): ParsedTraceParent? {
            val parts = trimmed.split('-')
            if (parts.size < 4)
                return null

            val version = parts[0].lowercase()
            if (version.length != 2 || !isLowerHex(version) || version == "ff")
                return null
            if (version == "00" && parts.size != 4)
                return null

            val traceId = parts[1].lowercase()
            val parentSpanId = parts[2].lowercase()
            val flags = parts[3].lowercase()
            if (!isValidTraceId(traceId) || !isValidSpanId(parentSpanId))
                return null
            if (flags.length != 2 || !isLowerHex(flags))
                return null

            val sampled = (flags.toInt(16) and 0x01) != 0
            return ParsedTraceParent(traceId, parentSpanId, sampled)
        }

        /**
         * Trims and validates an incoming `tracestate` header, rejecting control characters or
         * oversized payloads.
         *
         * @param raw raw `tracestate` header value, or `null`.
         * @return the sanitized `tracestate`, or `null` when absent or unsafe.
         */
        private fun sanitizeTraceState(raw: String?): String? {
            val trimmed = raw?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_TRACESTATE_LENGTH }
                ?: return null
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F })
                return null

            return trimmed
        }

        /**
         * Parses an incoming W3C `traceparent` header into a local server [TraceContext].
         *
         * When the header is valid, a fresh local `spanId` is generated while preserving the
         * upstream `traceId`, `parentSpanId`, and sampled flag. When missing or malformed, a fresh
         * root context is created with [defaultSampled] so invalid headers never break requests.
         *
         * @param header raw `traceparent` header value, or `null` when absent.
         * @param traceState raw `tracestate` header value, or `null` when absent.
         * @param correlationId optional validated correlation token.
         * @param defaultSampled sampling decision applied when creating a new root trace.
         * @return the parsed child [TraceContext] or a newly generated root [TraceContext].
         */
        fun fromTraceParent(
            header: String?,
            traceState: String? = null,
            correlationId: String? = null,
            defaultSampled: Boolean = true
        ): TraceContext {
            val validCorrelation = correlationId?.takeIf(::isValidCorrelationId)
            val parsed = header?.trim()
                ?.let(::parseValidTraceParent)
                ?: return createRoot(sampled = defaultSampled, correlationId = validCorrelation)

            return TraceContext(
                traceId = parsed.traceId,
                spanId = generateSpanId(),
                parentSpanId = parsed.parentSpanId,
                sampled = parsed.sampled,
                traceState = sanitizeTraceState(traceState),
                correlationId = validCorrelation
            )
        }
    }

    init {
        require(isValidTraceId(traceId)) { "traceId must be 32 non-zero lowercase hex chars" }
        require(isValidSpanId(spanId)) { "spanId must be 16 non-zero lowercase hex chars" }
        require(parentSpanId == null || isValidSpanId(parentSpanId)) {
            "parentSpanId must be 16 non-zero lowercase hex chars"
        }
        require(correlationId == null || isValidCorrelationId(correlationId)) {
            "correlationId must match [A-Za-z0-9_-]{8,64}"
        }
    }

    /**
     * Formats this context as a W3C `traceparent` header (`00-<traceId>-<spanId>-<flags>`).
     *
     * @return the formatted W3C `traceparent` header value.
     */
    fun toTraceParent(): String {
        val flags = if (sampled)
            "01"
        else
            "00"
        return "00-$traceId-$spanId-$flags"
    }

    /**
     * Derives a child [TraceContext] sharing the same `traceId` with a fresh `spanId`.
     *
     * @return a new [TraceContext] whose `parentSpanId` points to this context's `spanId`.
     */
    fun newChildSpan(): TraceContext =
        copy(spanId = generateSpanId(), parentSpanId = spanId)
}

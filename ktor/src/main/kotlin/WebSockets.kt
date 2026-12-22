package fr.shikkanime.ktor

import fr.shikkanime.core.LoggerFactory
import io.ktor.http.ContentType
import io.ktor.http.HeaderValue
import io.ktor.http.HttpHeaders
import io.ktor.http.parseHeaderValue
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.application
import io.ktor.server.routing.route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketDeflateExtension
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialFormat
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.zip.Deflater
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class WebSocketFormat(
    val subprotocol: String,
    val contentType: ContentType,
) {
    JSON("json", ContentType.Application.Json),
    CBOR("cbor", ContentType.Application.Cbor),
    PROTOBUF("protobuf", ContentType.Application.ProtoBuf),
}

@OptIn(ExperimentalSerializationApi::class)
data class WebSocketSerializationConfig(
    val json: Json = defaultJson,
    val cbor: Cbor = defaultCbor,
    val protoBuf: ProtoBuf = defaultProtoBuf,
    val supportedFormats: Set<WebSocketFormat> = WebSocketFormat.entries.toSet(),
    val defaultFormat: WebSocketFormat = WebSocketFormat.JSON,
)

@PublishedApi
@OptIn(ExperimentalSerializationApi::class)
internal data class WebSocketRouteOverrides(
    val json: Json? = null,
    val cbor: Cbor? = null,
    val protoBuf: ProtoBuf? = null,
    val formats: Set<WebSocketFormat>? = null,
    val defaultFormat: WebSocketFormat? = null,
)

private const val DEFAULT_MIN_COMPRESSION_BYTES = 256

private val WebSocketConfigAttribute: AttributeKey<WebSocketSerializationConfig> =
    AttributeKey("ShikkanimeWebSocketConfig")

private class WebSocketSessionStats {
    val framesSent = AtomicLong(0)
    val bytesSent = AtomicLong(0)
    val framesReceived = AtomicLong(0)
    val bytesReceived = AtomicLong(0)
}

private class EncodedWebSocketFrame(
    val frame: Frame,
    val byteSize: Long,
)

private class PreferredSubprotocolSelector(
    private val subprotocol: String,
) : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation {
        val rawHeader = context.call.request.headers[HttpHeaders.SecWebSocketProtocol]
            ?: return RouteSelectorEvaluation.FailedParameter
        val offered = parseHeaderValue(rawHeader)
            .map(HeaderValue::value)
        val index = offered.indexOf(subprotocol)
        if (index < 0)
            return RouteSelectorEvaluation.FailedParameter
        return RouteSelectorEvaluation.Success(quality = 1.0 / (index + 1))
    }
}

private class FallbackSubprotocolSelector(
    private val supportedSubprotocols: Set<String>,
) : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation {
        val rawHeader = context.call.request.headers[HttpHeaders.SecWebSocketProtocol]
            ?: return RouteSelectorEvaluation.Constant
        val offered = parseHeaderValue(rawHeader)
            .map(HeaderValue::value)
        return if (offered.any(supportedSubprotocols::contains))
            RouteSelectorEvaluation.FailedParameter
        else
            RouteSelectorEvaluation.Constant
    }
}

@PublishedApi
@OptIn(ExperimentalSerializationApi::class)
internal object WebSocketFlowHandler {
    private const val FORMAT_QUERY_PARAM = "format"
    private const val MILLIS_IN_NANOSECONDS = 1_000_000.0
    private const val KIBIBYTE = 1_024.0
    private const val KIBIBYTE_FORMAT = "%.2f KiB"
    private const val MEBIBYTE = 1_048_576.0
    private const val MEBIBYTE_FORMAT = "%.2f MiB"

    private val logger = LoggerFactory.getLogger()

    /**
     * Registers a multi-protocol WebSocket route on [route] that negotiates JSON, CBOR, or Protobuf
     * per connected client and streams [flow] emissions with session lifecycle logging.
     *
     * @param T payload type emitted by [flow].
     * @param route Ktor routing scope owning the WebSocket route.
     * @param path WebSocket route path relative to [route].
     * @param flow stream of payloads pushed to each connected session.
     * @param serializer kotlinx serializer matching [T].
     * @param overrides optional per-route serializer and format overrides.
     * @param onIncomingText callback invoked for each incoming UTF-8 text frame.
     * @param onIncomingBinary callback invoked for each incoming binary frame.
     */
    fun <T> register(
        route: Route,
        path: String,
        flow: Flow<T>,
        serializer: KSerializer<T>,
        overrides: WebSocketRouteOverrides,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
        onIncomingBinary: suspend DefaultWebSocketServerSession.(ByteArray) -> Unit,
    ) {
        val config = resolveConfig(route, overrides)
        val supportedSubprotocols = config.supportedFormats.mapTo(HashSet(), WebSocketFormat::subprotocol)

        route.route(path) {
            config.supportedFormats.forEach { format ->
                createChild(PreferredSubprotocolSelector(format.subprotocol))
                    .webSocket(protocol = format.subprotocol) {
                        handleSession(
                            path = path,
                            format = format,
                            config = config,
                            flow = flow,
                            serializer = serializer,
                            onIncomingText = onIncomingText,
                            onIncomingBinary = onIncomingBinary,
                        )
                    }
            }
            createChild(FallbackSubprotocolSelector(supportedSubprotocols))
                .webSocket {
                    val format = resolveFallbackFormat(call, config)
                    handleSession(
                        path = path,
                        format = format,
                        config = config,
                        flow = flow,
                        serializer = serializer,
                        onIncomingText = onIncomingText,
                        onIncomingBinary = onIncomingBinary,
                    )
                }
        }
    }

    /**
     * Merges application-level WebSocket configuration with optional route-level [overrides] and validates it.
     *
     * @param route route whose owning application holds the base configuration.
     * @param overrides optional per-route serializer and format overrides.
     * @return validated [WebSocketSerializationConfig] for the route.
     */
    private fun resolveConfig(
        route: Route,
        overrides: WebSocketRouteOverrides,
    ): WebSocketSerializationConfig {
        val base = route.application.attributes.getOrNull(WebSocketConfigAttribute)
            ?: WebSocketSerializationConfig()
        val resolved = WebSocketSerializationConfig(
            json = overrides.json ?: base.json,
            cbor = overrides.cbor ?: base.cbor,
            protoBuf = overrides.protoBuf ?: base.protoBuf,
            supportedFormats = overrides.formats ?: base.supportedFormats,
            defaultFormat = overrides.defaultFormat ?: base.defaultFormat,
        )
        validateConfig(resolved)
        return resolved
    }

    /**
     * Selects the wire format when no supported `Sec-WebSocket-Protocol` subprotocol was negotiated.
     *
     * @param call incoming WebSocket upgrade call.
     * @param config active format configuration.
     * @return chosen [WebSocketFormat] based on `?format=`, `Accept`, or [WebSocketSerializationConfig.defaultFormat].
     */
    private fun resolveFallbackFormat(
        call: ApplicationCall,
        config: WebSocketSerializationConfig,
    ): WebSocketFormat {
        val queryParam = call.request.queryParameters[FORMAT_QUERY_PARAM]
            ?.trim()
            ?.lowercase()
        val queryMatch = queryParam?.let { requested ->
            config.supportedFormats.firstOrNull { format -> format.subprotocol == requested }
        }
        if (queryMatch != null)
            return queryMatch
        return resolveAcceptFormat(call.request.headers[HttpHeaders.Accept], config)
            ?: config.defaultFormat
    }

    /**
     * Matches the highest-quality non-wildcard media type in [acceptHeader] against supported formats.
     *
     * @param acceptHeader raw HTTP `Accept` header value, if present.
     * @param config active format configuration.
     * @return matching [WebSocketFormat], or `null` when none matches.
     */
    private fun resolveAcceptFormat(
        acceptHeader: String?,
        config: WebSocketSerializationConfig,
    ): WebSocketFormat? {
        if (acceptHeader.isNullOrBlank())
            return null
        val sorted = parseHeaderValue(acceptHeader)
            .sortedByDescending(HeaderValue::quality)
        for (entry in sorted) {
            val requested = runCatching { ContentType.parse(entry.value) }
                .getOrNull() ?: continue
            if (requested == ContentType.Any)
                continue
            val match = config.supportedFormats.firstOrNull { format ->
                format.contentType.match(requested)
            }
            if (match != null)
                return match
        }
        return null
    }

    /**
     * Runs one WebSocket session, logging its start, negotiated format, duration, and frame/byte counters.
     *
     * @param T payload type emitted by [flow].
     * @param path route path used in session logs.
     * @param format negotiated wire format for this session.
     * @param config serializer configuration matching [format].
     * @param flow stream of outbound payloads.
     * @param serializer kotlinx serializer matching [T].
     * @param onIncomingText callback invoked for each incoming text frame.
     * @param onIncomingBinary callback invoked for each incoming binary frame.
     */
    private suspend fun <T> DefaultWebSocketServerSession.handleSession(
        path: String,
        format: WebSocketFormat,
        config: WebSocketSerializationConfig,
        flow: Flow<T>,
        serializer: KSerializer<T>,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
        onIncomingBinary: suspend DefaultWebSocketServerSession.(ByteArray) -> Unit,
    ) {
        logger.info("Start - WS $path [${format.subprotocol}]")
        val start = System.nanoTime()
        val stats = WebSocketSessionStats()
        val collector = launch {
            collectOutbound(path, format, config, flow, serializer, stats)
        }
        try {
            receiveInbound(path, format, stats, onIncomingText, onIncomingBinary)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            collector.cancel()
            val durationMs = (System.nanoTime() - start) / MILLIS_IN_NANOSECONDS
            logger.info(
                "End - WS $path [${format.subprotocol}] (${"%.2f ms".format(durationMs)}; " +
                    "sent: ${stats.framesSent.get()} (${formatBytes(stats.bytesSent.get())}), " +
                    "received: ${stats.framesReceived.get()} (${formatBytes(stats.bytesReceived.get())}))"
            )
        }
    }

    /**
     * Collects outbound payloads from [flow], encodes them in [format], sends them, and records sent stats.
     *
     * @param T payload type emitted by [flow].
     * @param path route path used in error logs.
     * @param format negotiated wire format for this session.
     * @param config serializer configuration matching [format].
     * @param flow stream of outbound payloads.
     * @param serializer kotlinx serializer matching [T].
     * @param stats mutable frame and byte counters for the active session.
     */
    private suspend fun <T> DefaultWebSocketServerSession.collectOutbound(
        path: String,
        format: WebSocketFormat,
        config: WebSocketSerializationConfig,
        flow: Flow<T>,
        serializer: KSerializer<T>,
        stats: WebSocketSessionStats,
    ) {
        try {
            flow.collect { payload ->
                val encoded = encodeFrame(format, config, serializer, payload)
                send(encoded.frame)
                stats.framesSent.incrementAndGet()
                stats.bytesSent.addAndGet(encoded.byteSize)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ClosedSendChannelException) {
            // Client disconnected while an outbound frame was being flushed.
        } catch (exception: Exception) {
            logger.log(
                Level.WARNING,
                "Error - WS $path [${format.subprotocol}] (outbound): ${exception.message}",
                exception,
            )
        }
    }

    /**
     * Encodes [payload] into a text or binary WebSocket frame using the serializer for [format].
     *
     * @param T payload type.
     * @param format negotiated wire format.
     * @param config serializer configuration.
     * @param serializer kotlinx serializer matching [T].
     * @param payload value to encode.
     * @return encoded frame paired with its payload byte size.
     */
    private fun <T> encodeFrame(
        format: WebSocketFormat,
        config: WebSocketSerializationConfig,
        serializer: KSerializer<T>,
        payload: T,
    ): EncodedWebSocketFrame =
        when (format) {
            WebSocketFormat.JSON -> {
                val text = config.json.encodeToString(serializer, payload)
                EncodedWebSocketFrame(
                    frame = Frame.Text(text),
                    byteSize = text.toByteArray(Charsets.UTF_8).size
                        .toLong(),
                )
            }

            WebSocketFormat.CBOR -> {
                val bytes = config.cbor.encodeToByteArray(serializer, payload)
                EncodedWebSocketFrame(Frame.Binary(true, bytes), bytes.size.toLong())
            }

            WebSocketFormat.PROTOBUF -> {
                val bytes = config.protoBuf.encodeToByteArray(serializer, payload)
                EncodedWebSocketFrame(Frame.Binary(true, bytes), bytes.size.toLong())
            }
        }

    /**
     * Reads incoming text and binary frames, records received stats, and dispatches to callbacks.
     *
     * @param path route path used in error logs.
     * @param format negotiated wire format used in error logs.
     * @param stats mutable frame and byte counters for the active session.
     * @param onIncomingText callback invoked for each incoming text frame.
     * @param onIncomingBinary callback invoked for each incoming binary frame.
     */
    private suspend fun DefaultWebSocketServerSession.receiveInbound(
        path: String,
        format: WebSocketFormat,
        stats: WebSocketSessionStats,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
        onIncomingBinary: suspend DefaultWebSocketServerSession.(ByteArray) -> Unit,
    ) {
        for (frame in incoming) {
            when (frame) {
                is Frame.Text -> {
                    val text = frame.readText()
                    stats.framesReceived.incrementAndGet()
                    stats.bytesReceived.addAndGet(
                        text.toByteArray(Charsets.UTF_8).size
                            .toLong()
                    )
                    invokeIncomingHandler(path, format) { onIncomingText(text) }
                }

                is Frame.Binary -> {
                    val bytes = frame.readBytes()
                    stats.framesReceived.incrementAndGet()
                    stats.bytesReceived.addAndGet(bytes.size.toLong())
                    invokeIncomingHandler(path, format) { onIncomingBinary(bytes) }
                }

                else -> continue
            }
        }
    }

    /**
     * Executes an inbound frame callback while logging non-cancellation exceptions.
     *
     * @param path route path used in error logs.
     * @param format negotiated wire format used in error logs.
     * @param handler suspend callback processing the decoded frame.
     */
    private suspend fun invokeIncomingHandler(
        path: String,
        format: WebSocketFormat,
        handler: suspend () -> Unit,
    ) {
        try {
            handler()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logger.log(
                Level.SEVERE,
                "Error - WS $path [${format.subprotocol}] (inbound): ${exception.message}",
                exception,
            )
        }
    }

    /**
     * Formats a byte count using bytes, kibibytes, or mebibytes.
     *
     * @param bytes non-negative byte count.
     * @return human-readable binary size.
     */
    private fun formatBytes(bytes: Long): String =
        when {
            bytes < KIBIBYTE -> "$bytes B"
            bytes < MEBIBYTE -> KIBIBYTE_FORMAT.format(bytes / KIBIBYTE)
            else -> MEBIBYTE_FORMAT.format(bytes / MEBIBYTE)
        }
}

/**
 * Validates that [config] enables at least one format and contains [WebSocketSerializationConfig.defaultFormat].
 *
 * @param config WebSocket serialization configuration to validate.
 */
private fun validateConfig(config: WebSocketSerializationConfig) {
    require(config.supportedFormats.isNotEmpty()) {
        "At least one WebSocketFormat must be supported."
    }
    require(config.defaultFormat in config.supportedFormats) {
        "Default WebSocket format ${config.defaultFormat} must be in supportedFormats ${config.supportedFormats}."
    }
}

/**
 * Resolves the kotlinx [SerialFormat] matching [WebSocketSerializationConfig.defaultFormat].
 *
 * @param config validated WebSocket serialization configuration.
 * @return serializer registered as Ktor's default WebSocket content converter.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun defaultSerialFormat(config: WebSocketSerializationConfig): SerialFormat =
    when (config.defaultFormat) {
        WebSocketFormat.JSON -> config.json
        WebSocketFormat.CBOR -> config.cbor
        WebSocketFormat.PROTOBUF -> config.protoBuf
    }

/**
 * Installs Ktor server WebSockets with multi-protocol serialization (JSON, CBOR, Protobuf),
 * `permessage-deflate` compression, and keep-alive pings.
 *
 * @receiver Ktor application where WebSockets are enabled.
 * @param pingPeriod interval between ping control frames sent to clients.
 * @param timeout maximum duration to wait for a pong response before closing the socket.
 * @param maxFrameSize maximum allowed size in bytes for incoming frames.
 * @param json JSON serializer used when negotiating [WebSocketFormat.JSON].
 * @param cbor CBOR serializer used when negotiating [WebSocketFormat.CBOR].
 * @param protoBuf Protobuf serializer used when negotiating [WebSocketFormat.PROTOBUF].
 * @param supportedFormats set of wire formats enabled for WebSocket routes.
 * @param defaultFormat fallback format when a client does not negotiate a supported protocol.
 * @param compressionEnabled whether RFC 7692 `permessage-deflate` frame compression is negotiated.
 * @param compressionMinimumSize minimum frame payload size in bytes before compression is applied.
 */
@OptIn(ExperimentalSerializationApi::class)
fun Application.configureWebSockets(
    pingPeriod: Duration = 15.seconds,
    timeout: Duration = 15.seconds,
    maxFrameSize: Long = Long.MAX_VALUE,
    json: Json = defaultJson,
    cbor: Cbor = defaultCbor,
    protoBuf: ProtoBuf = defaultProtoBuf,
    supportedFormats: Set<WebSocketFormat> = WebSocketFormat.entries.toSet(),
    defaultFormat: WebSocketFormat = WebSocketFormat.JSON,
    compressionEnabled: Boolean = true,
    compressionMinimumSize: Int = DEFAULT_MIN_COMPRESSION_BYTES,
) {
    require(compressionMinimumSize >= 0) {
        "compressionMinimumSize must be non-negative."
    }
    val config = WebSocketSerializationConfig(
        json = json,
        cbor = cbor,
        protoBuf = protoBuf,
        supportedFormats = supportedFormats,
        defaultFormat = defaultFormat,
    )
    validateConfig(config)
    attributes.put(WebSocketConfigAttribute, config)
    install(WebSockets) {
        this.contentConverter = KotlinxWebsocketSerializationConverter(defaultSerialFormat(config))
        this.pingPeriod = pingPeriod
        this.timeout = timeout
        this.maxFrameSize = maxFrameSize
        this.masking = false
        if (compressionEnabled) {
            extensions {
                install(WebSocketDeflateExtension) {
                    compressionLevel = Deflater.DEFAULT_COMPRESSION
                    compressIfBiggerThan(bytes = compressionMinimumSize)
                }
            }
        }
    }
}

/**
 * Exposes a WebSocket endpoint that negotiates JSON, CBOR, or Protobuf per client and streams [flow].
 *
 * Each connected client selects its format independently via `Sec-WebSocket-Protocol` (`json`,
 * `cbor`, `protobuf`), the `?format=` query parameter, the `Accept` header, or [defaultFormat].
 * JSON is emitted as text frames; CBOR and Protobuf are emitted as binary frames. When a
 * `StateFlow` is passed, newly connected clients immediately receive the current value before
 * observing subsequent updates. Session start/end lifecycle metrics are logged like HTTP requests.
 *
 * @receiver Ktor routing scope owning the WebSocket route.
 * @param T serializable payload type emitted by [flow].
 * @param path WebSocket route path relative to the enclosing route scope.
 * @param flow hot or cold stream of payloads serialized and broadcast to connected clients.
 * @param json optional per-route override for the JSON serializer.
 * @param cbor optional per-route override for the CBOR serializer.
 * @param protoBuf optional per-route override for the Protobuf serializer.
 * @param formats optional per-route subset of enabled [WebSocketFormat] entries.
 * @param defaultFormat optional per-route fallback format.
 * @param onIncomingBinary optional handler invoked for each incoming binary frame.
 * @param onIncomingText optional handler invoked for each incoming UTF-8 text frame.
 */
@OptIn(ExperimentalSerializationApi::class)
@Suppress("method-reference")
inline fun <reified T> Route.webSocketFlow(
    path: String,
    flow: Flow<T>,
    json: Json? = null,
    cbor: Cbor? = null,
    protoBuf: ProtoBuf? = null,
    formats: Set<WebSocketFormat>? = null,
    defaultFormat: WebSocketFormat? = null,
    crossinline onIncomingBinary: suspend DefaultWebSocketServerSession.(ByteArray) -> Unit = {},
    crossinline onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit = {},
) {
    WebSocketFlowHandler.register(
        route = this,
        path = path,
        flow = flow,
        serializer = serializer<T>(),
        overrides = WebSocketRouteOverrides(
            json = json,
            cbor = cbor,
            protoBuf = protoBuf,
            formats = formats,
            defaultFormat = defaultFormat,
        ),
        onIncomingText = { text -> onIncomingText(text) },
        onIncomingBinary = { bytes -> onIncomingBinary(bytes) },
    )
}

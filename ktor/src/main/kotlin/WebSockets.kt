package fr.shikkanime.ktor

import fr.shikkanime.core.LoggerFactory
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class WebSocketSessionStats {
    val framesSent = AtomicLong(0)
    val bytesSent = AtomicLong(0)
    val framesReceived = AtomicLong(0)
    val bytesReceived = AtomicLong(0)
}

@PublishedApi
internal object WebSocketFlowHandler {
    private const val MILLIS_IN_NANOSECONDS = 1_000_000.0
    private const val KIBIBYTE = 1_024.0
    private const val KIBIBYTE_FORMAT = "%.2f KiB"
    private const val MEBIBYTE = 1_048_576.0
    private const val MEBIBYTE_FORMAT = "%.2f MiB"

    private val logger = LoggerFactory.getLogger()

    /**
     * Registers a WebSocket route on [route] that streams [flow] entries as text frames with lifecycle logging.
     *
     * @param T payload type emitted by [flow].
     * @param route Ktor routing scope owning the WebSocket route.
     * @param path WebSocket route path relative to [route].
     * @param flow stream of payloads pushed to each connected session.
     * @param encode serializer converting a payload into its UTF-8 text frame representation.
     * @param onIncomingText callback invoked for each incoming text frame.
     */
    fun <T> register(
        route: Route,
        path: String,
        flow: Flow<T>,
        encode: (T) -> String,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
    ) {
        route.webSocket(path) {
            handleSession(path, flow, encode, onIncomingText)
        }
    }

    /**
     * Runs one WebSocket session, logging its start, end summary, duration, and frame/byte counters.
     *
     * @param T payload type emitted by [flow].
     * @param path route path used in session logs.
     * @param flow stream of outbound payloads.
     * @param encode serializer converting outbound payloads into text.
     * @param onIncomingText callback invoked for each incoming text frame.
     */
    private suspend fun <T> DefaultWebSocketServerSession.handleSession(
        path: String,
        flow: Flow<T>,
        encode: (T) -> String,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
    ) {
        logger.info("Start - WS $path")
        val start = System.nanoTime()
        val stats = WebSocketSessionStats()
        val collector = launch {
            collectOutbound(path, flow, encode, stats)
        }
        try {
            receiveInbound(path, stats, onIncomingText)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            collector.cancel()
            val durationMs = (System.nanoTime() - start) / MILLIS_IN_NANOSECONDS
            logger.info(
                "End - WS $path (${"%.2f ms".format(durationMs)}; " +
                    "sent: ${stats.framesSent.get()} (${formatBytes(stats.bytesSent.get())}), " +
                    "received: ${stats.framesReceived.get()} (${formatBytes(stats.bytesReceived.get())}))"
            )
        }
    }

    /**
     * Collects outbound payloads from [flow], sends them as text frames, and records sent stats.
     *
     * @param T payload type emitted by [flow].
     * @param path route path used in error logs.
     * @param flow stream of outbound payloads.
     * @param encode serializer converting payloads into text frames.
     * @param stats mutable frame and byte counters for the active session.
     */
    private suspend fun <T> DefaultWebSocketServerSession.collectOutbound(
        path: String,
        flow: Flow<T>,
        encode: (T) -> String,
        stats: WebSocketSessionStats,
    ) {
        try {
            flow.collect { payload ->
                val text = encode(payload)
                send(Frame.Text(text))
                stats.framesSent.incrementAndGet()
                stats.bytesSent.addAndGet(
                    text.toByteArray(Charsets.UTF_8)
                        .size
                        .toLong()
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ClosedSendChannelException) {
            // Client disconnected while an outbound frame was being flushed.
        } catch (exception: Exception) {
            logger.log(Level.WARNING, "Error - WS $path (outbound): ${exception.message}", exception)
        }
    }

    /**
     * Reads incoming text frames, records received stats, and dispatches them to [onIncomingText].
     *
     * @param path route path used in error logs.
     * @param stats mutable frame and byte counters for the active session.
     * @param onIncomingText callback invoked for each incoming text frame.
     */
    private suspend fun DefaultWebSocketServerSession.receiveInbound(
        path: String,
        stats: WebSocketSessionStats,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
    ) {
        for (frame in incoming) {
            if (frame !is Frame.Text)
                continue
            val text = frame.readText()
            stats.framesReceived.incrementAndGet()
            stats.bytesReceived.addAndGet(
                text.toByteArray(Charsets.UTF_8)
                    .size
                    .toLong()
            )
            invokeIncomingHandler(path, text, onIncomingText)
        }
    }

    /**
     * Invokes [onIncomingText] while logging non-cancellation failures without aborting the session summary.
     *
     * @param path route path used in error logs.
     * @param text decoded UTF-8 frame text.
     * @param onIncomingText callback invoked for the frame.
     */
    private suspend fun DefaultWebSocketServerSession.invokeIncomingHandler(
        path: String,
        text: String,
        onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit,
    ) {
        try {
            onIncomingText(text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Error - WS $path (inbound): ${exception.message}", exception)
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
 * Installs Ktor server WebSockets configured with kotlinx JSON serialization and keep-alive pings.
 *
 * @receiver Ktor application where WebSockets are enabled.
 * @param pingPeriod interval between ping control frames sent to clients.
 * @param timeout maximum duration to wait for a pong response before closing the socket.
 * @param maxFrameSize maximum allowed size in bytes for incoming frames.
 * @param json JSON serializer wired into [KotlinxWebsocketSerializationConverter].
 */
fun Application.configureWebSockets(
    pingPeriod: Duration = 15.seconds,
    timeout: Duration = 15.seconds,
    maxFrameSize: Long = Long.MAX_VALUE,
    json: Json = defaultJson,
) {
    install(WebSockets) {
        this.contentConverter = KotlinxWebsocketSerializationConverter(json)
        this.pingPeriod = pingPeriod
        this.timeout = timeout
        this.maxFrameSize = maxFrameSize
        this.masking = false
    }
}

/**
 * Exposes a WebSocket endpoint that pushes every emission of [flow] to each connected client as JSON.
 *
 * When a `StateFlow` is passed, newly connected clients immediately receive the current value
 * before observing subsequent updates. The collector coroutine is cancelled cleanly on disconnect,
 * and session start/end lifecycle metrics are logged like HTTP requests.
 *
 * @receiver Ktor routing scope owning the WebSocket route.
 * @param T serializable payload type emitted by [flow].
 * @param path WebSocket route path relative to the enclosing route scope.
 * @param flow hot or cold stream of payloads serialized and broadcast to the connected client.
 * @param json JSON format used to encode emitted values into text frames.
 * @param onIncomingText optional handler invoked for each text frame sent by the client.
 */
@Suppress("method-reference")
inline fun <reified T> Route.webSocketFlow(
    path: String,
    flow: Flow<T>,
    json: Json = defaultJson,
    crossinline onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit = {},
) {
    WebSocketFlowHandler.register(
        route = this,
        path = path,
        flow = flow,
        encode = { payload -> json.encodeToString(payload) },
        onIncomingText = { text -> onIncomingText(text) },
    )
}

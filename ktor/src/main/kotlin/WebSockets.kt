package fr.shikkanime.ktor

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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
 * before observing subsequent updates. The collector coroutine is cancelled cleanly on disconnect.
 *
 * @receiver Ktor routing scope owning the WebSocket route.
 * @param T serializable payload type emitted by [flow].
 * @param path WebSocket route path relative to the enclosing route scope.
 * @param flow hot or cold stream of payloads serialized and broadcast to the connected client.
 * @param json JSON format used to encode emitted values into text frames.
 * @param onIncomingText optional handler invoked for each text frame sent by the client.
 */
inline fun <reified T> Route.webSocketFlow(
    path: String,
    flow: Flow<T>,
    json: Json = defaultJson,
    crossinline onIncomingText: suspend DefaultWebSocketServerSession.(String) -> Unit = {},
) {
    webSocket(path) {
        val collector = launch {
            flow.collect { payload ->
                send(Frame.Text(json.encodeToString(payload)))
            }
        }
        try {
            for (frame in incoming) {
                if (frame is Frame.Text)
                    onIncomingText(frame.readText())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            collector.cancel()
        }
    }
}

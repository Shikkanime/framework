package fr.shikkanime.ktor

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

@Serializable
private data class SampleEvent(
    val step: String,
    val count: Int,
)

class WebSocketsTest {
    @Test
    @DisplayName("webSocketFlow sends initial StateFlow value and subsequent updates")
    fun `webSocketFlow sends initial StateFlow value and subsequent updates`() {
        val flow = MutableStateFlow(SampleEvent(step = "initial", count = 0))
        testApplication {
            application {
                configureDefaultModules()
                configureWebSockets()
                routing {
                    webSocketFlow("/ws/events", flow)
                }
            }
            val wsClient = createClient {
                install(ClientWebSockets)
            }
            wsClient.webSocket("/ws/events") {
                val firstFrame = incoming.receive() as Frame.Text
                val first = defaultJson.decodeFromString(SampleEvent.serializer(), firstFrame.readText())
                assertEquals(SampleEvent("initial", 0), first)

                flow.value = SampleEvent(step = "updated", count = 1)
                val secondFrame = incoming.receive() as Frame.Text
                val second = defaultJson.decodeFromString(SampleEvent.serializer(), secondFrame.readText())
                assertEquals(SampleEvent("updated", 1), second)
                close()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow broadcasts independently to concurrent clients")
    fun `webSocketFlow broadcasts independently to concurrent clients`() {
        val flow = MutableStateFlow(SampleEvent(step = "start", count = 1))
        testApplication {
            application {
                configureDefaultModules()
                configureWebSockets()
                routing {
                    webSocketFlow("/ws/events", flow)
                }
            }
            val wsClient = createClient {
                install(ClientWebSockets)
            }
            val readyA = CompletableDeferred<Unit>()
            val readyB = CompletableDeferred<Unit>()
            withTimeout(5_000) {
                val clientA = async {
                    wsClient.webSocket("/ws/events") {
                        val first = incoming.receive() as Frame.Text
                        assertEquals(SampleEvent("start", 1), decode(first.readText()))
                        readyA.complete(Unit)
                        close()
                    }
                }
                val clientB = async {
                    wsClient.webSocket("/ws/events") {
                        val first = incoming.receive() as Frame.Text
                        assertEquals(SampleEvent("start", 1), decode(first.readText()))
                        readyB.complete(Unit)
                        val second = incoming.receive() as Frame.Text
                        assertEquals(SampleEvent("after-close", 2), decode(second.readText()))
                        close()
                    }
                }
                readyA.await()
                readyB.await()
                clientA.await()
                flow.value = SampleEvent(step = "after-close", count = 2)
                clientB.await()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow forwards incoming client text frames to handler")
    fun `webSocketFlow forwards incoming client text frames to handler`() {
        val flow = MutableStateFlow(SampleEvent(step = "ready", count = 0))
        val received = CompletableDeferred<String>()
        testApplication {
            application {
                configureDefaultModules()
                configureWebSockets()
                routing {
                    webSocketFlow("/ws/events", flow) { message ->
                        received.complete(message)
                    }
                }
            }
            val wsClient = createClient {
                install(ClientWebSockets)
            }
            wsClient.webSocket("/ws/events") {
                incoming.receive()
                send(Frame.Text("ping-from-client"))
                assertEquals("ping-from-client", withTimeout(5_000) { received.await() })
                close()
            }
        }
    }

    /**
     * Decodes a JSON text frame into [SampleEvent].
     *
     * @param payload raw JSON string payload.
     * @return decoded [SampleEvent] instance.
     */
    private fun decode(payload: String): SampleEvent =
        defaultJson.decodeFromString(SampleEvent.serializer(), payload)
}

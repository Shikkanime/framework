package fr.shikkanime.ktor

import fr.shikkanime.core.LoggerFactory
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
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

    @Test
    @DisplayName("webSocketFlow logs session start and end with frame and byte counts")
    fun `webSocketFlow logs session start and end with frame and byte counts`() {
        val records = CopyOnWriteArrayList<LogRecord>()
        val ended = CompletableDeferred<Unit>()
        val handler = capturingHandler(records, ended)
        val logger = LoggerFactory.getLogger(WebSocketFlowHandler::class.java)
        logger.addHandler(handler)
        try {
            val flow = MutableStateFlow(SampleEvent(step = "first", count = 1))
            val received = CompletableDeferred<Unit>()
            testApplication {
                application {
                    configureDefaultModules()
                    configureWebSockets()
                    routing {
                        webSocketFlow("/ws/events", flow) {
                            received.complete(Unit)
                        }
                    }
                }
                val wsClient = createClient {
                    install(ClientWebSockets)
                }
                wsClient.webSocket("/ws/events") {
                    incoming.receive()
                    flow.value = SampleEvent(step = "second", count = 2)
                    incoming.receive()
                    send(Frame.Text("hello"))
                    withTimeout(5_000) { received.await() }
                    close()
                }
                withTimeout(5_000) { ended.await() }
            }
            val messages = records.map(LogRecord::getMessage)
            assertTrue(messages.any { it == "Start - WS /ws/events" }, "Missing start log in $messages")
            assertTrue(
                messages.any {
                    it.startsWith("End - WS /ws/events (") &&
                        it.contains("sent: 2 (") &&
                        it.contains("received: 1 (5 B)")
                },
                "Missing end summary log in $messages"
            )
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    @DisplayName("webSocketFlow logs inbound handler exceptions without dropping session summary")
    fun `webSocketFlow logs inbound handler exceptions without dropping session summary`() {
        val records = CopyOnWriteArrayList<LogRecord>()
        val ended = CompletableDeferred<Unit>()
        val handler = capturingHandler(records, ended)
        val logger = LoggerFactory.getLogger(WebSocketFlowHandler::class.java)
        logger.addHandler(handler)
        try {
            val flow = MutableStateFlow(SampleEvent(step = "ready", count = 0))
            val invoked = CompletableDeferred<Unit>()
            testApplication {
                application {
                    configureDefaultModules()
                    configureWebSockets()
                    routing {
                        webSocketFlow("/ws/events", flow) {
                            invoked.complete(Unit)
                            throw IllegalStateException("boom")
                        }
                    }
                }
                val wsClient = createClient {
                    install(ClientWebSockets)
                }
                wsClient.webSocket("/ws/events") {
                    incoming.receive()
                    send(Frame.Text("trigger"))
                    withTimeout(5_000) { invoked.await() }
                    close()
                }
                withTimeout(5_000) { ended.await() }
            }
            assertTrue(
                records.any {
                    it.level == Level.SEVERE &&
                        it.message.contains("Error - WS /ws/events (inbound): boom")
                },
                "Missing inbound error log in ${records.map(LogRecord::getMessage)}"
            )
            assertTrue(
                records.any { it.message.startsWith("End - WS /ws/events (") },
                "Missing end summary log in ${records.map(LogRecord::getMessage)}"
            )
        } finally {
            logger.removeHandler(handler)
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

    /**
     * Creates a JUL handler that stores emitted records and signals [ended] once the session end log arrives.
     *
     * @param records thread-safe list collecting observed log records.
     * @param ended deferred completed when an `End - WS /ws/events (` record is published.
     * @return temporary [Handler] attached during the test.
     */
    private fun capturingHandler(
        records: CopyOnWriteArrayList<LogRecord>,
        ended: CompletableDeferred<Unit>,
    ): Handler =
        object : Handler() {
            override fun publish(record: LogRecord) {
                records.add(record)
                if (record.message?.startsWith("End - WS /ws/events (") == true)
                    ended.complete(Unit)
            }

            override fun flush() {}

            override fun close() {}
        }
}

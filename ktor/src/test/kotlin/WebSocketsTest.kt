package fr.shikkanime.ktor

import fr.shikkanime.core.LoggerFactory
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketDeflateExtension
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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

@OptIn(ExperimentalSerializationApi::class)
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
                assertEquals(SampleEvent("initial", 0), decodeJson(firstFrame.readText()))

                flow.value = SampleEvent(step = "updated", count = 1)
                val secondFrame = incoming.receive() as Frame.Text
                assertEquals(SampleEvent("updated", 1), decodeJson(secondFrame.readText()))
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
                        assertEquals(SampleEvent("start", 1), decodeJson(first.readText()))
                        readyA.complete(Unit)
                        close()
                    }
                }
                val clientB = async {
                    wsClient.webSocket("/ws/events") {
                        val first = incoming.receive() as Frame.Text
                        assertEquals(SampleEvent("start", 1), decodeJson(first.readText()))
                        readyB.complete(Unit)
                        val second = incoming.receive() as Frame.Text
                        assertEquals(SampleEvent("after-close", 2), decodeJson(second.readText()))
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
            assertTrue(messages.any { it == "Start - WS /ws/events [json]" }, "Missing start log in $messages")
            assertTrue(
                messages.any {
                    it.startsWith("End - WS /ws/events [json] (") &&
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
                        it.message.contains("Error - WS /ws/events [json] (inbound): boom")
                },
                "Missing inbound error log in ${records.map(LogRecord::getMessage)}"
            )
            assertTrue(
                records.any { it.message.startsWith("End - WS /ws/events [json] (") },
                "Missing end summary log in ${records.map(LogRecord::getMessage)}"
            )
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    @DisplayName("webSocketFlow negotiates CBOR via Sec-WebSocket-Protocol and echoes subprotocol")
    fun `webSocketFlow negotiates CBOR via Sec-WebSocket-Protocol and echoes subprotocol`() {
        val flow = MutableStateFlow(SampleEvent(step = "initial", count = 1))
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
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.SecWebSocketProtocol, "cbor") },
            ) {
                assertEquals("cbor", call.response.headers[HttpHeaders.SecWebSocketProtocol])
                val firstFrame = incoming.receive() as Frame.Binary
                assertEquals(SampleEvent("initial", 1), decodeCbor(firstFrame.readBytes()))

                flow.value = SampleEvent(step = "updated", count = 2)
                val secondFrame = incoming.receive() as Frame.Binary
                assertEquals(SampleEvent("updated", 2), decodeCbor(secondFrame.readBytes()))
                close()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow negotiates Protobuf via Sec-WebSocket-Protocol and respects preference order")
    fun `webSocketFlow negotiates Protobuf via Sec-WebSocket-Protocol and respects preference order`() {
        val flow = MutableStateFlow(SampleEvent(step = "proto", count = 7))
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
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.SecWebSocketProtocol, "protobuf, cbor, json") },
            ) {
                assertEquals("protobuf", call.response.headers[HttpHeaders.SecWebSocketProtocol])
                val frame = incoming.receive() as Frame.Binary
                assertEquals(SampleEvent("proto", 7), decodeProtoBuf(frame.readBytes()))
                close()
            }
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.SecWebSocketProtocol, "json, protobuf") },
            ) {
                assertEquals("json", call.response.headers[HttpHeaders.SecWebSocketProtocol])
                val frame = incoming.receive() as Frame.Text
                assertEquals(SampleEvent("proto", 7), decodeJson(frame.readText()))
                close()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow negotiates format via query parameter and Accept header without subprotocol")
    fun `webSocketFlow negotiates format via query parameter and Accept header without subprotocol`() {
        val flow = MutableStateFlow(SampleEvent(step = "fallback", count = 3))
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
            wsClient.webSocket("/ws/events?format=cbor") {
                assertNull(call.response.headers[HttpHeaders.SecWebSocketProtocol])
                val frame = incoming.receive() as Frame.Binary
                assertEquals(SampleEvent("fallback", 3), decodeCbor(frame.readBytes()))
                close()
            }
            wsClient.webSocket(
                urlString = "/ws/events",
                request = {
                    header(HttpHeaders.Accept, "application/protobuf;q=0.9, application/json;q=0.5")
                },
            ) {
                assertNull(call.response.headers[HttpHeaders.SecWebSocketProtocol])
                val frame = incoming.receive() as Frame.Binary
                assertEquals(SampleEvent("fallback", 3), decodeProtoBuf(frame.readBytes()))
                close()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow serves JSON, CBOR, and Protobuf clients concurrently on the same route")
    fun `webSocketFlow serves JSON, CBOR, and Protobuf clients concurrently on the same route`() {
        val flow = MutableStateFlow(SampleEvent(step = "init", count = 0))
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
            val jsonReady = CompletableDeferred<Unit>()
            val cborReady = CompletableDeferred<Unit>()
            val protoReady = CompletableDeferred<Unit>()
            withTimeout(5_000) {
                val jsonJob = async {
                    wsClient.webSocket("/ws/events") {
                        assertEquals(SampleEvent("init", 0), decodeJson((incoming.receive() as Frame.Text).readText()))
                        jsonReady.complete(Unit)
                        assertEquals(SampleEvent("live", 9), decodeJson((incoming.receive() as Frame.Text).readText()))
                        close()
                    }
                }
                val cborJob = async {
                    wsClient.webSocket(
                        urlString = "/ws/events",
                        request = { header(HttpHeaders.SecWebSocketProtocol, "cbor") },
                    ) {
                        assertEquals(
                            SampleEvent("init", 0),
                            decodeCbor((incoming.receive() as Frame.Binary).readBytes()),
                        )
                        cborReady.complete(Unit)
                        assertEquals(
                            SampleEvent("live", 9),
                            decodeCbor((incoming.receive() as Frame.Binary).readBytes()),
                        )
                        close()
                    }
                }
                val protoJob = async {
                    wsClient.webSocket("/ws/events?format=protobuf") {
                        assertEquals(
                            SampleEvent("init", 0),
                            decodeProtoBuf((incoming.receive() as Frame.Binary).readBytes()),
                        )
                        protoReady.complete(Unit)
                        assertEquals(
                            SampleEvent("live", 9),
                            decodeProtoBuf((incoming.receive() as Frame.Binary).readBytes()),
                        )
                        close()
                    }
                }
                jsonReady.await()
                cborReady.await()
                protoReady.await()
                flow.value = SampleEvent(step = "live", count = 9)
                jsonJob.await()
                cborJob.await()
                protoJob.await()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow forwards incoming binary frames and records byte counts")
    fun `webSocketFlow forwards incoming binary frames and records byte counts`() {
        val records = CopyOnWriteArrayList<LogRecord>()
        val ended = CompletableDeferred<Unit>()
        val handler = capturingHandler(records, ended)
        val logger = LoggerFactory.getLogger(WebSocketFlowHandler::class.java)
        logger.addHandler(handler)
        try {
            val flow = MutableStateFlow(SampleEvent(step = "ready", count = 0))
            val received = CompletableDeferred<ByteArray>()
            val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
            testApplication {
                application {
                    configureDefaultModules()
                    configureWebSockets()
                    routing {
                        webSocketFlow(
                            path = "/ws/events",
                            flow = flow,
                            onIncomingBinary = { bytes -> received.complete(bytes) },
                        )
                    }
                }
                val wsClient = createClient {
                    install(ClientWebSockets)
                }
                wsClient.webSocket(
                    urlString = "/ws/events",
                    request = { header(HttpHeaders.SecWebSocketProtocol, "cbor") },
                ) {
                    incoming.receive()
                    send(Frame.Binary(true, payload))
                    assertArrayEquals(payload, withTimeout(5_000) { received.await() })
                    close()
                }
                withTimeout(5_000) { ended.await() }
            }
            val messages = records.map(LogRecord::getMessage)
            assertTrue(
                messages.any {
                    it.startsWith("End - WS /ws/events [cbor] (") &&
                        it.contains("received: 1 (6 B)")
                },
                "Missing CBOR binary end log in $messages"
            )
        } finally {
            logger.removeHandler(handler)
        }
    }

    @Test
    @DisplayName("webSocketFlow restricts formats when configured with a subset")
    fun `webSocketFlow restricts formats when configured with a subset`() {
        val flow = MutableStateFlow(SampleEvent(step = "subset", count = 4))
        testApplication {
            application {
                configureDefaultModules()
                configureWebSockets()
                routing {
                    webSocketFlow(
                        path = "/ws/events",
                        flow = flow,
                        formats = setOf(WebSocketFormat.JSON, WebSocketFormat.CBOR),
                    )
                }
            }
            val wsClient = createClient {
                install(ClientWebSockets)
            }
            wsClient.webSocket("/ws/events?format=protobuf") {
                val frame = incoming.receive() as Frame.Text
                assertEquals(SampleEvent("subset", 4), decodeJson(frame.readText()))
                close()
            }
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.Accept, "application/protobuf") },
            ) {
                val frame = incoming.receive() as Frame.Text
                assertEquals(SampleEvent("subset", 4), decodeJson(frame.readText()))
                close()
            }
        }
    }

    @Test
    @DisplayName("webSocketFlow negotiates permessage-deflate compression and transfers payloads above threshold")
    fun `webSocketFlow negotiates permessage-deflate compression and transfers payloads above threshold`() {
        val largeEvent = SampleEvent(step = "x".repeat(512), count = 42)
        val rawJsonBytes = defaultJson.encodeToString(SampleEvent.serializer(), largeEvent)
            .toByteArray(Charsets.UTF_8)
        val flow = MutableStateFlow(largeEvent)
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
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.SecWebSocketExtensions, "permessage-deflate") },
            ) {
                val extensions = call.response.headers[HttpHeaders.SecWebSocketExtensions]
                assertTrue(
                    extensions?.contains("permessage-deflate") == true,
                    "Expected permessage-deflate in '$extensions'",
                )
                val rawFrame = incoming.receive() as Frame.Text
                assertTrue(rawFrame.rsv1, "Expected compressed frame (rsv1=true)")
                assertTrue(
                    rawFrame.data.size < rawJsonBytes.size,
                    "Expected compressed size (${rawFrame.data.size}) < raw (${rawJsonBytes.size})",
                )
                val inflater = WebSocketDeflateExtension.install {}
                val decodedFrame = inflater.processIncomingFrame(rawFrame) as Frame.Text
                assertEquals(largeEvent, decodeJson(decodedFrame.readText()))
                close()
            }
            wsClient.webSocket(
                urlString = "/ws/events",
                request = {
                    header(HttpHeaders.SecWebSocketProtocol, "cbor")
                    header(HttpHeaders.SecWebSocketExtensions, "permessage-deflate")
                },
            ) {
                val extensions = call.response.headers[HttpHeaders.SecWebSocketExtensions]
                assertTrue(
                    extensions?.contains("permessage-deflate") == true,
                    "Expected permessage-deflate in '$extensions'",
                )
                val rawFrame = incoming.receive() as Frame.Binary
                assertTrue(rawFrame.rsv1, "Expected compressed CBOR frame (rsv1=true)")
                val inflater = WebSocketDeflateExtension.install {}
                val decodedFrame = inflater.processIncomingFrame(rawFrame) as Frame.Binary
                assertEquals(largeEvent, decodeCbor(decodedFrame.readBytes()))
                close()
            }
        }
    }

    @Test
    @DisplayName("configureWebSockets skips permessage-deflate when compressionEnabled is false")
    fun `configureWebSockets skips permessage-deflate when compressionEnabled is false`() {
        val largeEvent = SampleEvent(step = "x".repeat(512), count = 5)
        val flow = MutableStateFlow(largeEvent)
        testApplication {
            application {
                configureDefaultModules()
                configureWebSockets(compressionEnabled = false)
                routing {
                    webSocketFlow("/ws/events", flow)
                }
            }
            val wsClient = createClient {
                install(ClientWebSockets)
            }
            wsClient.webSocket(
                urlString = "/ws/events",
                request = { header(HttpHeaders.SecWebSocketExtensions, "permessage-deflate") },
            ) {
                assertNull(call.response.headers[HttpHeaders.SecWebSocketExtensions])
                val frame = incoming.receive() as Frame.Text
                assertTrue(!frame.rsv1, "Expected uncompressed frame (rsv1=false)")
                assertEquals(largeEvent, decodeJson(frame.readText()))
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
    private fun decodeJson(payload: String): SampleEvent =
        defaultJson.decodeFromString(SampleEvent.serializer(), payload)

    /**
     * Decodes a CBOR binary frame into [SampleEvent].
     *
     * @param payload raw CBOR byte array payload.
     * @return decoded [SampleEvent] instance.
     */
    private fun decodeCbor(payload: ByteArray): SampleEvent =
        defaultCbor.decodeFromByteArray(SampleEvent.serializer(), payload)

    /**
     * Decodes a Protobuf binary frame into [SampleEvent].
     *
     * @param payload raw Protobuf byte array payload.
     * @return decoded [SampleEvent] instance.
     */
    private fun decodeProtoBuf(payload: ByteArray): SampleEvent =
        defaultProtoBuf.decodeFromByteArray(SampleEvent.serializer(), payload)

    /**
     * Creates a JUL handler that stores emitted records and signals [ended] once the session end log arrives.
     *
     * @param records thread-safe list collecting observed log records.
     * @param ended deferred completed when an `End - WS /ws/events` record is published.
     * @return temporary [Handler] attached during the test.
     */
    private fun capturingHandler(
        records: CopyOnWriteArrayList<LogRecord>,
        ended: CompletableDeferred<Unit>,
    ): Handler =
        object : Handler() {
            override fun publish(record: LogRecord) {
                records.add(record)
                if (record.message?.startsWith("End - WS /ws/events ") == true)
                    ended.complete(Unit)
            }

            override fun flush() {}

            override fun close() {}
        }
}

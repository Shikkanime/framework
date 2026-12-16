package fr.shikkanime.ktor

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ResponseSizePluginTest {

    @Nested
    @DisplayName("tests for ResponseSizeRecorder streaming and sized payloads")
    inner class ResponseSizeTests {

        @Test
        @DisplayName("should record exact size for sized and unsized streaming responses without altering body")
        fun `should record exact size for sized and unsized streaming responses without altering body`() =
            testApplication {
                // Given
                val streamedPayload = ByteArray(16_384) { index -> (index % 127).toByte() }
                val streamCall = AtomicReference<ApplicationCall?>()
                val observedSizedSize = AtomicLong(-1L)
                val observedEmptySize = AtomicLong(-1L)

                application {
                    this@application.install(ResponseSizeRecorder)
                    routing {
                        get("/sized") {
                            call.respondBytes("hello-world".toByteArray(), ContentType.Text.Plain)
                            observedSizedSize.set(
                                call.attributes.getOrNull(ResponseSizeAttribute) ?: -1L
                            )
                        }
                        get("/stream-read") {
                            streamCall.set(call)
                            call.respond(
                                object : OutgoingContent.ReadChannelContent() {
                                    override val contentType: ContentType =
                                        ContentType.Application.OctetStream

                                    override fun readFrom(): ByteReadChannel =
                                        ByteReadChannel(streamedPayload)
                                }
                            )
                        }
                        get("/empty") {
                            call.respond(HttpStatusCode.NoContent)
                            observedEmptySize.set(
                                call.attributes.getOrNull(ResponseSizeAttribute) ?: -1L
                            )
                        }
                        get("/write-channel") {
                            call.respondBytesWriter(ContentType.Text.Plain) {
                                writeFully("streamed-ok".toByteArray())
                            }
                        }
                    }
                }

                // When
                val sizedResponse = client.get("/sized")
                val streamedResponse = client.get("/stream-read")
                val streamedBytes = streamedResponse.bodyAsBytes()
                val emptyResponse = client.get("/empty")
                val writeChannelResponse = client.get("/write-channel")

                // Then
                assertEquals(HttpStatusCode.OK, sizedResponse.status)
                assertEquals("hello-world", sizedResponse.bodyAsText())
                assertEquals(11L, observedSizedSize.get())

                assertEquals(HttpStatusCode.OK, streamedResponse.status)
                assertArrayEquals(streamedPayload, streamedBytes)
                assertEquals(
                    streamedPayload.size.toLong(),
                    streamCall.get()
                        ?.attributes
                        ?.getOrNull(ResponseSizeAttribute)
                )

                assertEquals(HttpStatusCode.NoContent, emptyResponse.status)
                assertEquals(0L, observedEmptySize.get())

                assertEquals(HttpStatusCode.OK, writeChannelResponse.status)
                assertEquals("streamed-ok", writeChannelResponse.bodyAsText())
            }
    }
}

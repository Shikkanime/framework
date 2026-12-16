package fr.shikkanime.ktor

import fr.shikkanime.core.telemetry.TelemetryContextHolder
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyTo

val ResponseSizeAttribute: AttributeKey<Long> = AttributeKey("ResponseSize")

/**
 * Wraps an unsized [OutgoingContent.ReadChannelContent] in a streaming writer that counts bytes
 * as they are written without materializing the payload in RAM.
 */
private class CountingReadChannelContent(
    private val delegate: OutgoingContent.ReadChannelContent,
    private val onMeasured: (Long) -> Unit
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType?
        get() =
            delegate.contentType

    override val contentLength: Long?
        get() =
            delegate.contentLength

    override val status: HttpStatusCode?
        get() =
            delegate.status

    override val headers: Headers
        get() =
            delegate.headers

    override suspend fun writeTo(channel: ByteWriteChannel) {
        var copiedBytes = 0L
        try {
            copiedBytes = delegate.readFrom()
                .copyTo(channel)
        } finally {
            onMeasured(copiedBytes)
        }
    }
}

val ResponseSizeRecorder: ApplicationPlugin<Unit> =
    createApplicationPlugin(name = "ResponseSizeRecorder") {
        on(ResponseBodyReadyForSend) { context, call, content ->
            val knownLength = content.contentLength
            if (knownLength != null) {
                call.attributes.put(ResponseSizeAttribute, knownLength)
                TelemetryContextHolder.current()
                    ?.recordResponseBytes(knownLength)
                return@on
            }

            when (content) {
                is OutgoingContent.NoContent -> {
                    call.attributes.put(ResponseSizeAttribute, 0L)
                    TelemetryContextHolder.current()
                        ?.recordResponseBytes(0L)
                }

                is OutgoingContent.ByteArrayContent -> {
                    val payload = content.bytes()
                    val size = payload.size.toLong()
                    call.attributes.put(ResponseSizeAttribute, size)
                    TelemetryContextHolder.current()
                        ?.recordResponseBytes(size)
                }

                is OutgoingContent.ReadChannelContent -> {
                    val activeTelemetry = TelemetryContextHolder.current()
                    context.transformBodyTo(
                        CountingReadChannelContent(content) { bytes ->
                            call.attributes.put(ResponseSizeAttribute, bytes)
                            activeTelemetry?.recordResponseBytes(bytes)
                        }
                    )
                }

                else -> Unit
            }
        }
    }

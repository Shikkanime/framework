package fr.shikkanime.ktor

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

// Call attribute carrying the size of the response payload, in bytes.
// Populated by ResponseSizeRecorder once the outgoing content is ready to be sent,
// and read by the request logs to report a response size.
val ResponseSizeAttribute: AttributeKey<Long> = AttributeKey("ResponseSize")

// Records the size of every response payload into ResponseSizeAttribute.
// Measuring the outgoing content at send time guarantees size availability regardless of engine/format.
val ResponseSizeRecorder: ApplicationPlugin<Unit> =
    createApplicationPlugin(name = "ResponseSizeRecorder") {
        on(ResponseBodyReadyForSend) { context, call, content ->
            val bytes: ByteArray? = when (content) {
                is OutgoingContent.ByteArrayContent -> content.bytes()
                is OutgoingContent.NoContent -> ByteArray(0)
                else -> null
            }

            if (bytes != null) {
                call.attributes.put(ResponseSizeAttribute, bytes.size.toLong())
            } else if (content is OutgoingContent.ReadChannelContent) {
                // A streamed payload carries no size anywhere: materialize it once, measure it,
                // and send the very same bytes.
                val materialized = content
                    .readFrom()
                    .readRemaining()
                    .readByteArray()

                call.attributes.put(ResponseSizeAttribute, materialized.size.toLong())
                context.transformBodyTo(
                    object : OutgoingContent.ByteArrayContent() {
                        override val contentType: ContentType? = content.contentType
                        override val headers: Headers = content.headers
                        override fun bytes(): ByteArray =
                            materialized
                    }
                )
            }
        }
    }

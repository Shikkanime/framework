package fr.shikkanime.monitoring.internal

import fr.shikkanime.core.telemetry.RequestTelemetry
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.contentLength
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.coroutineContext

internal val RequestTelemetryAttribute: AttributeKey<RequestTelemetry> =
    AttributeKey("ShikkanimeRequestTelemetry")

/**
 * Installs a lightweight receive-pipeline hook that measures streaming or chunked incoming
 * request bodies whenever `Content-Length` is absent.
 *
 * Known `Content-Length` requests pay zero pipeline overhead because their byte size is captured
 * directly from the request header before routing runs.
 *
 * @param application Ktor [Application] whose receive pipeline is instrumented.
 */
internal fun installRequestBodySizeHook(application: Application) {
    application.receivePipeline.intercept(ApplicationReceivePipeline.Before) { subject ->
        val incoming = subject as? ByteReadChannel ?: return@intercept
        if (call.request.contentLength() != null)
            return@intercept
        val telemetry = call.attributes.getOrNull(RequestTelemetryAttribute) ?: return@intercept

        val countingChannel = CoroutineScope(coroutineContext)
            .writer(autoFlush = true) {
                val copied = incoming.copyTo(channel)
                telemetry.recordRequestBytes(copied)
            }
            .channel
        proceedWith(countingChannel)
    }
}

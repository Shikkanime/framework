package fr.shikkanime.ktor.tracing

import fr.shikkanime.ktor.tracing.models.SpanRecord

/**
 * Non-blocking sink receiving completed [SpanRecord] instances from Ktor server and client plugins.
 *
 * Implementations called on request paths must return immediately without blocking on disk or
 * network I/O.
 */
interface SpanExporter : AutoCloseable {
    /**
     * Enqueues or records [span] without blocking the caller thread.
     *
     * @param span completed telemetry span to export.
     */
    fun export(span: SpanRecord)

    /**
     * Releases underlying resources, flushing any buffered spans when applicable.
     */
    override fun close() {}
}

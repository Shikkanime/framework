package fr.shikkanime.ktor.tracing.impl

import fr.shikkanime.ktor.tracing.SpanExporter
import fr.shikkanime.ktor.tracing.models.SpanRecord

/**
 * Default no-op [SpanExporter] performing zero I/O while keeping W3C header propagation active.
 */
object NoopSpanExporter : SpanExporter {
    override fun export(span: SpanRecord) {
        // Intentional no-op exporter.
    }
}

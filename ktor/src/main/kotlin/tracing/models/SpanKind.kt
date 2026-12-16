package fr.shikkanime.ktor.tracing.models

import kotlinx.serialization.Serializable

/**
 * Classifies the role of a recorded [SpanRecord] within a distributed trace.
 */
@Serializable
enum class SpanKind {
    SERVER,
    CLIENT,
    INTERNAL
}

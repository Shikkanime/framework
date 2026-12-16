package fr.shikkanime.exposed

import fr.shikkanime.core.telemetry.TelemetryContextHolder
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi

/**
 * Exposed [StatementInterceptor] recording SQL query count and execution duration into the
 * active thread's [TelemetryContextHolder].
 *
 * Adds near-zero overhead when no request or job telemetry is active on the calling thread.
 */
internal object DatabaseTelemetryInterceptor : StatementInterceptor {
    private val statementStartNanos = ThreadLocal<Long?>()

    override fun beforeExecution(transaction: Transaction, context: StatementContext) {
        if (TelemetryContextHolder.current() != null)
            statementStartNanos.set(System.nanoTime())
    }

    override fun afterExecution(
        transaction: Transaction,
        contexts: List<StatementContext>,
        executedStatement: PreparedStatementApi
    ) {
        val started = statementStartNanos.get() ?: return
        statementStartNanos.remove()
        val telemetry = TelemetryContextHolder.current() ?: return
        val elapsedNanos = (System.nanoTime() - started).coerceAtLeast(0L)
        telemetry.recordDbQuery(elapsedNanos)
    }
}

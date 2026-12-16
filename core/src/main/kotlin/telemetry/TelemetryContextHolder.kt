package fr.shikkanime.core.telemetry

/**
 * Thread-scoped holder binding the active [RequestTelemetry] to the executing thread.
 *
 * Bridges suspending coroutine execution in `:monitoring` with synchronous blocking database and
 * cache calls in `:exposed` and `:cache` without adding coroutine or Ktor dependencies to `:core`.
 */
object TelemetryContextHolder {
    private val currentTelemetry = ThreadLocal<RequestTelemetry?>()

    /**
     * Returns the [RequestTelemetry] currently bound to the calling thread, or `null` when absent.
     *
     * @return active [RequestTelemetry] instance, or `null`.
     */
    fun current(): RequestTelemetry? =
        currentTelemetry.get()

    /**
     * Binds [telemetry] to the calling thread and returns any previously bound instance.
     *
     * Passing `null` removes the thread-local entry to avoid retaining references across pooled threads.
     *
     * @param telemetry new [RequestTelemetry] to bind, or `null` to clear.
     * @return previously bound [RequestTelemetry], or `null` if none was set.
     */
    fun set(telemetry: RequestTelemetry?): RequestTelemetry? {
        val previous = currentTelemetry.get()
        if (telemetry == null)
            currentTelemetry.remove()
        else
            currentTelemetry.set(telemetry)
        return previous
    }

    /**
     * Restores [previous] as the bound [RequestTelemetry] on the calling thread, clearing when `null`.
     *
     * @param previous prior [RequestTelemetry] returned by [set], or `null`.
     */
    fun restore(previous: RequestTelemetry?) {
        if (previous == null)
            currentTelemetry.remove()
        else
            currentTelemetry.set(previous)
    }

    /**
     * Executes [block] with [telemetry] bound to the calling thread and restores prior state afterward.
     *
     * @param telemetry active [RequestTelemetry] to bind for the duration of [block].
     * @param block operation executed with telemetry active.
     * @return value returned by [block].
     */
    fun <T> withTelemetry(telemetry: RequestTelemetry, block: () -> T): T {
        val previous = set(telemetry)
        return try {
            block()
        } finally {
            restore(previous)
        }
    }
}

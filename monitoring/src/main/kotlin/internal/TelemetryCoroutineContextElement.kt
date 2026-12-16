package fr.shikkanime.monitoring.internal

import fr.shikkanime.core.telemetry.RequestTelemetry
import fr.shikkanime.core.telemetry.TelemetryContextHolder
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Saved per-thread execution state captured on coroutine resumption and restored on suspension.
 */
internal data class TelemetryThreadState(
    val previousTelemetry: RequestTelemetry?,
    val cpuStartNanos: Long,
    val allocatedStartBytes: Long
)

/**
 * Coroutine [ThreadContextElement] bridging [TelemetryContextHolder] across thread hops and
 * accumulating per-segment JVM CPU time and heap allocations for a single HTTP request.
 */
internal class TelemetryCoroutineContextElement(
    private val telemetry: RequestTelemetry,
    private val trackResources: Boolean
) : ThreadContextElement<TelemetryThreadState> {
    companion object Key : CoroutineContext.Key<TelemetryCoroutineContextElement>

    override val key: CoroutineContext.Key<*>
        get() =
            Key

    override fun updateThreadContext(context: CoroutineContext): TelemetryThreadState {
        val previous = TelemetryContextHolder.set(telemetry)
        val cpuStart = if (trackResources)
            JvmResourceMonitor.currentThreadCpuTimeNanos()
        else
            -1L
        val allocatedStart = if (trackResources)
            JvmResourceMonitor.currentThreadAllocatedBytes()
        else
            -1L

        return TelemetryThreadState(
            previousTelemetry = previous,
            cpuStartNanos = cpuStart,
            allocatedStartBytes = allocatedStart
        )
    }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: TelemetryThreadState
    ) {
        if (trackResources) {
            recordCpuDelta(oldState.cpuStartNanos)
            recordAllocatedDelta(oldState.allocatedStartBytes)
        }
        TelemetryContextHolder.restore(oldState.previousTelemetry)
    }

    /**
     * Adds elapsed thread CPU nanoseconds since [cpuStartNanos] when both endpoints are valid.
     *
     * @param cpuStartNanos thread CPU baseline captured on coroutine resumption.
     */
    private fun recordCpuDelta(cpuStartNanos: Long) {
        if (cpuStartNanos < 0L)
            return
        val cpuEnd = JvmResourceMonitor.currentThreadCpuTimeNanos()
        if (cpuEnd > cpuStartNanos)
            telemetry.addCpuTimeNanos(cpuEnd - cpuStartNanos)
    }

    /**
     * Adds allocated thread heap bytes since [allocatedStartBytes] when both endpoints are valid.
     *
     * @param allocatedStartBytes thread allocation baseline captured on coroutine resumption.
     */
    private fun recordAllocatedDelta(allocatedStartBytes: Long) {
        if (allocatedStartBytes < 0L)
            return
        val allocatedEnd = JvmResourceMonitor.currentThreadAllocatedBytes()
        if (allocatedEnd > allocatedStartBytes)
            telemetry.addAllocatedBytes(allocatedEnd - allocatedStartBytes)
    }
}

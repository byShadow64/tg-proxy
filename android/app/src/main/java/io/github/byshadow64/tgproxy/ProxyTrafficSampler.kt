package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.ui.TrafficRate
import kotlin.math.roundToLong

internal const val TRAFFIC_HISTORY_SIZE = 30

/** Turns per-session proxy counters into snapshots with a bounded, rolling rate history. */
internal class ProxyTrafficSampler(private val nowNanos: () -> Long = System::nanoTime) {
    private data class Counters(val received: Long, val sent: Long, val time: Long)

    private val idle = TrafficRate()
    private var previous: Counters? = null
    private var history: List<TrafficRate> = emptyList()

    fun reset() {
        previous = null
        history = emptyList()
    }

    fun sample(receivedBytes: Long, sentBytes: Long): List<TrafficRate> {
        val next = Counters(receivedBytes.coerceAtLeast(0L), sentBytes.coerceAtLeast(0L), nowNanos())
        val last = previous
        if (last == null || next.received < last.received || next.sent < last.sent) {
            previous = next
            history = emptyList()
            return history
        }

        val elapsed = next.time - last.time
        if (elapsed <= 0L) return history
        previous = next
        // A sample after a long scheduling pause should not look like continuous transfer.
        if (elapsed > 5_000_000_000L) {
            history = emptyList()
            return history
        }

        val seconds = elapsed / 1_000_000_000.0
        val rate = TrafficRate(
            receivedBytesPerSecond = ((next.received - last.received) / seconds).roundToLong(),
            sentBytesPerSecond = ((next.sent - last.sent) / seconds).roundToLong(),
        )
        if (history.isEmpty() && rate == idle) return history
        val samples = history.takeLast(TRAFFIC_HISTORY_SIZE - 1) + rate
        history = samples.takeIf { values -> values.any { it != idle } }.orEmpty()
        return history
    }
}

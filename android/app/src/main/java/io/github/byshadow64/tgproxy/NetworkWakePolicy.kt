package io.github.byshadow64.tgproxy

/** A quiet listener or idle socket does not keep the CPU awake for the whole foreground session. */
internal class NetworkWakePolicy(private val nowMs: () -> Long) {
    private var active = 0
    private var up = 0L
    private var down = 0L
    private var until = 0L
    private var lastProgress: Long? = null
    private var nextProbeAt = 0L

    // Protect the first handoff from a sleeping client briefly. A port check or
    // a stale entry must not renew this window, even if it reconnects in a loop.
    @Synchronized fun pendingClient(count: Int): Boolean {
        val now = nowMs()
        if (count != 1 || active != 0 || now < nextProbeAt) return false
        active = count
        until = now + PROBE_WINDOW_MS
        nextProbeAt = now + SETUP_WINDOW_MS
        return true
    }

    @Synchronized fun hasClients() = active > 0

    @Synchronized fun clientReady(count: Int) {
        if (count <= 0) return
        active = count
        until = maxOf(until, nowMs() + SETUP_WINDOW_MS)
    }
    @Synchronized fun update(count: Int, bytesUp: Long, bytesDown: Long): Boolean {
        val now = nowMs()
        val sent = (bytesUp - up).coerceAtLeast(0)
        val received = (bytesDown - down).coerceAtLeast(0)
        if (sent > 0 || received > 0) {
            // Sparse control traffic gets time to finish, but cannot renew the
            // whole transfer window. Frequent small packets still count as a burst.
            val continuous = lastProgress?.let { now - it in 0L..5_000L } == true
            val window = if (continuous || sent >= 1024 || received >= 1024)
                TRANSFER_WINDOW_MS else SHORT_WINDOW_MS
            until = maxOf(until, now + window)
            lastProgress = now
        }
        active = count; up = bytesUp; down = bytesDown
        if (active == 0 || now >= until) until = 0
        if (active == 0) lastProgress = null
        return until != 0L
    }

    // Sample at full speed throughout the same setup and transfer windows that hold
    // the wake lock. A silent, established connection can resume without a new accept,
    // so check it sooner than an empty listener.
    @Synchronized fun sampleIntervalMs(visible: Boolean) = when {
        visible || until != 0L -> LIVE_SAMPLE_MS
        active > 0 -> 2_000L
        // Accept, service stop, network change and returning to the UI all signal
        // the sampler. Only a fallback health check is needed without clients.
        else -> EMPTY_HEALTH_CHECK_MS
    }

    @Synchronized fun reset() { active = 0; up = 0; down = 0; until = 0; lastProgress = null; nextProbeAt = 0 }
    companion object {
        internal const val LIVE_SAMPLE_MS = 1_000L
        internal const val EMPTY_HEALTH_CHECK_MS = 60_000L
        internal const val PROBE_WINDOW_MS = 3_000L
        internal const val SETUP_WINDOW_MS = 45_000L
        internal const val TRANSFER_WINDOW_MS = 20_000L
        internal const val SHORT_WINDOW_MS = 4_000L
        internal const val LOCK_TIMEOUT_MS = 65_000L
    }
}

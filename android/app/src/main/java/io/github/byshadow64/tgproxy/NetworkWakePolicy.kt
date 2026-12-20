package io.github.byshadow64.tgproxy

/** A quiet listener or idle socket does not keep the CPU awake for the whole foreground session. */
internal class NetworkWakePolicy(private val nowMs: () -> Long) {
    private var active = 0
    private var up = 0L
    private var down = 0L
    private var until = 0L

    @Synchronized fun connectionOpened(count: Int) {
        active = count
        until = maxOf(until, nowMs() + SETUP_WINDOW_MS)
    }
    @Synchronized fun update(count: Int, bytesUp: Long, bytesDown: Long): Boolean {
        val now = nowMs()
        if (bytesUp > up || bytesDown > down) until = now + TRANSFER_WINDOW_MS
        active = count; up = bytesUp; down = bytesDown
        if (active == 0 || now >= until) until = 0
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

    @Synchronized fun reset() { active = 0; up = 0; down = 0; until = 0 }
    companion object {
        internal const val LIVE_SAMPLE_MS = 1_000L
        internal const val EMPTY_HEALTH_CHECK_MS = 60_000L
        internal const val SETUP_WINDOW_MS = 45_000L
        internal const val TRANSFER_WINDOW_MS = 60_000L
        internal const val LOCK_TIMEOUT_MS = 65_000L
    }
}

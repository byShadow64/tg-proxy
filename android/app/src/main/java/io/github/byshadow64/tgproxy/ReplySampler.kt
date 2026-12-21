package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineStats
import io.github.byshadow64.tgproxy.ui.ConnectionQuality

/** Main-thread observer for one network of one listener. Uses the existing service ticker. */
internal class ReplySampler(
    private val baseline: EngineStats = EngineStats(),
    private val elapsedMillis: () -> Long,
) {
    private var previousBytes = if (baseline.replies != null) 0L else baseline.nativeReplyBytes ?: baseline.bytesDown
    private var receivedAt: Long? = null
    private var sentBeforeAdmission = baseline.bytesUp
    private var waitingSince: Long? = null

    fun sample(stats: EngineStats): ConnectionQuality {
        val now = elapsedMillis()
        val replies = stats.replies
        val received = replies?.bytes ?: stats.nativeReplyBytes ?: stats.bytesDown
        // Native totals survive network changes and closing old sockets is asynchronous.
        // Ignore residual bytes until a fresh client and a fresh upstream have appeared.
        val currentRoute = replies != null || (stats.totalConnections > baseline.totalConnections &&
            (stats.directConnections > baseline.directConnections || stats.relayConnections > baseline.relayConnections))
        if (currentRoute && received > previousBytes) receivedAt = now
        previousBytes = received
        if (stats.activeConnections == 0) sentBeforeAdmission = stats.bytesUp
        val waiting = currentRoute && receivedAt == null && stats.activeConnections > 0 && stats.bytesUp > sentBeforeAdmission
        waitingSince = if (waiting) waitingSince ?: now else null
        return ConnectionQuality(
            waitingForReply = waiting,
            firstReplyDelayed = waitingSince?.let { now - it >= 5_000L } == true,
            lastReplyAgeSeconds = receivedAt?.let { displayedAge((now - it).coerceAtLeast(0L) / 1_000) },
            chatRoute = replies?.chat,
            mediaRoute = replies?.media,
        )
    }

    // Avoid publishing a new UI state each second throughout a quiet night.
    private fun displayedAge(seconds: Long) = when {
        seconds < 5 -> 0L
        seconds < 60 -> seconds
        seconds < 3_600 -> seconds / 60 * 60
        seconds < 86_400 -> seconds / 3_600 * 3_600
        else -> seconds / 86_400 * 86_400
    }
}

package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineEvent
import io.github.byshadow64.tgproxy.core.EngineStage
import io.github.byshadow64.tgproxy.core.EventCode
import io.github.byshadow64.tgproxy.ui.ConnectionCheck

internal fun EngineEvent.failedHelperRoute(): Boolean = when (code) {
    EventCode.UPSTREAM_UNAVAILABLE, EventCode.TIMEOUT -> when (stage) {
        EngineStage.CONNECT, EngineStage.DNS, EngineStage.TLS, EngineStage.HELPER_SETUP,
        EngineStage.HELPER_LEASE, EngineStage.HELPER_AUTH, EngineStage.FIRST_REPLY -> true
        else -> false
    }
    EventCode.HELPER_DISCONNECTED, EventCode.HELPER_BUSY, EventCode.HELPER_REJECTED,
    EventCode.HELPER_LEASE_EXPIRED, EventCode.HELPER_ROUTE_REJECTED,
    EventCode.HELPER_INVALID_SETTINGS, EventCode.HELPER_PIN_MISMATCH -> true
    else -> false
}

/** One applied Helper-only listener. Called under the runtime's traffic lock. */
internal class HelperRouteMonitor(private val now: () -> Long) {
    private var lastFailure: Long? = null
    private var lastReply: Long? = null
    private var replyBytes = 0L
    var unavailable = false
        private set

    fun reset() {
        lastFailure = null
        lastReply = null
        replyBytes = 0
        unavailable = false
    }

    private fun answered() {
        lastReply = now()
        lastFailure = null
        unavailable = false
    }

    // Only payload delivered to a local client counts. TCP/TLS and Quick ACK are insufficient.
    fun sample(bytes: Long) {
        if (bytes > replyBytes) answered()
        replyBytes = bytes
    }

    fun checked(result: ConnectionCheck?) {
        when (result) {
            ConnectionCheck.PASSED, ConnectionCheck.CHAT_FAILED, ConnectionCheck.MEDIA_FAILED -> answered()
            ConnectionCheck.HELPER, ConnectionCheck.HELPER_TLS, ConnectionCheck.HELPER_CONNECT,
            ConnectionCheck.HELPER_ACCESS -> failed(explicit = true)
            else -> Unit
        }
    }

    fun failed(explicit: Boolean = false) {
        val time = now()
        if (lastReply?.let { time - it < 5_000 } == true) return
        // A manual check already tested both chat and media. Ordinary failures
        // have to repeat within a short window, independent of journal throttling.
        if (explicit || lastFailure?.let { time - it <= 20_000 } == true) unavailable = true
        lastFailure = time
    }
}

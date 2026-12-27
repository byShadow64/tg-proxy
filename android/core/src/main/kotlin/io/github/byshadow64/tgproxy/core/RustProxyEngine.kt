package io.github.byshadow64.tgproxy.core

import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Native engine for direct Telegram routes. The Android service owns its lifetime. */
class RustProxyEngine(
    private val config: EngineConfig,
    private val listener: (EngineEvent) -> Unit = {},
) : ProxyEngineController {
    @Volatile private var generation = 0L
    private var last = EngineStats()
    private val counters = LongArray(RustProxyBridge.COUNTER_COUNT)
    private var denied = 0L
    private var invalidHandshakes = 0L
    private var upstreamFailures = 0L

    @Synchronized override fun start() {
        if (generation != 0L) throw EngineException(EngineFailureCode.ALREADY_RUNNING)
        if (config.helper != null || config.automaticHelper || config.backupHelper != null || config.backupHelperProvider != null)
            throw EngineException(EngineFailureCode.RUST_UNSUPPORTED_HELPER)
        if (config.port !in 1..65535 || config.maxConnections !in 1..64) {
            throw EngineException(EngineFailureCode.INVALID_CONFIGURATION)
        }
        val secret = try { Obfuscated2.secret(config.secretHex) } catch (_: IllegalArgumentException) {
            throw EngineException(EngineFailureCode.INVALID_CONFIGURATION)
        }
        val started = try {
            RustProxyBridge.ensureLoaded()
            val words = ByteBuffer.wrap(secret)
            RustProxyBridge.nativeStart(config.port, config.maxConnections, words.long, words.long)
        } catch (_: LinkageError) {
            throw EngineException(EngineFailureCode.RUST_UNAVAILABLE)
        } finally {
            secret.fill(0)
        }
        if (started <= 0L) throw EngineException(when (started) {
            -2L -> EngineFailureCode.ALREADY_RUNNING
            -3L -> EngineFailureCode.INVALID_CONFIGURATION
            -4L -> EngineFailureCode.PORT_UNAVAILABLE
            else -> EngineFailureCode.RUST_UNAVAILABLE
        })
        generation = started
        last = EngineStats(state = EngineState.RUNNING, port = config.port)
        denied = 0L
        invalidHandshakes = 0L
        upstreamFailures = 0L
        try {
            thread(name = "tgproxy-rust-events", isDaemon = true) { observeActivity(started) }
        } catch (_: Exception) {
            generation = 0L
            RustProxyBridge.nativeStop(started)
            last = EngineStats()
            throw EngineException(EngineFailureCode.RUST_UNAVAILABLE)
        }
        emit(EventCode.STARTED)
    }

    @Synchronized override fun stop() {
        val current = generation
        if (current == 0L) return
        val stopped = snapshot().asStopped()
        generation = 0L
        RustProxyBridge.nativeStop(current)
        last = stopped
        emit(EventCode.STOPPED)
    }

    override fun networkChanged() {
        val current = generation
        if (current != 0L) RustProxyBridge.nativeNetworkChanged(current)
    }

    override fun refreshRoutes() {
        val current = generation
        if (current != 0L) RustProxyBridge.nativeRefreshRoutes(current)
    }

    @Synchronized override fun snapshot(): EngineStats {
        val current = generation
        if (current == 0L) return last.asStopped()
        if (RustProxyBridge.nativeSnapshot(current, counters) != 0) return last.asStopped()
        val next = EngineStats(
            state = EngineState.RUNNING,
            port = config.port,
            activeConnections = counters[RustProxyBridge.ACTIVE].toInt(),
            totalConnections = counters[RustProxyBridge.ACCEPTED],
            bytesUp = counters[RustProxyBridge.BYTES_UP],
            bytesDown = counters[RustProxyBridge.BYTES_DOWN],
            nativeReplyBytes = counters[RustProxyBridge.REPLY_BYTES],
            directConnections = counters[RustProxyBridge.TELEGRAM_CONNECTIONS],
            relayConnections = counters[RustProxyBridge.RELAY_CONNECTIONS],
        )
        val previous = last
        last = next
        if (next.directConnections > previous.directConnections) emit(EventCode.ROUTE_CONNECTED, route = RouteKind.DIRECT_WSS)
        if (next.relayConnections > previous.relayConnections) emit(EventCode.ROUTE_CONNECTED, route = RouteKind.RELAY_WSS)
        denied = reportIncreased(denied, counters[RustProxyBridge.DENIED], EventCode.CONNECTION_LIMIT)
        invalidHandshakes = reportIncreased(invalidHandshakes, counters[RustProxyBridge.INVALID_HANDSHAKES], EventCode.INVALID_HANDSHAKE)
        upstreamFailures = reportIncreased(upstreamFailures, counters[RustProxyBridge.UPSTREAM_FAILURES], EventCode.UPSTREAM_UNAVAILABLE)
        return last
    }

    private fun reportIncreased(previous: Long, current: Long, code: EventCode): Long {
        if (current > previous) emit(code)
        return current
    }

    private fun observeActivity(current: Long) {
        var known = 0
        while (generation == current) {
            val observed = RustProxyBridge.nativeAwaitActivity(current, known)
            if (generation != current) return
            if (observed < 0) {
                // Wake the service immediately. Its snapshot verifies whether
                // the listener stopped before making any change to the UI.
                emit(EventCode.STOPPED)
                return
            }
            // Same layout as activity_state in the Android bridge.
            val active = observed and 0xff
            val before = known and 0xff
            if (active != before) emit(if (active > before) EventCode.CONNECTION_OPENED else EventCode.CONNECTION_CLOSED, active)
            if (active > 0 && (observed ushr 8) != (known ushr 8)) emit(EventCode.CLIENT_READY, active)
            known = observed
        }
    }

    private fun emit(code: EventCode, active: Int = 0, route: RouteKind? = null) {
        try { listener(EngineEvent(code, active, route = route)) } catch (_: Exception) { /* Observers cannot affect the listener. */ }
    }

    private fun EngineStats.asStopped() = copy(state = EngineState.STOPPED, port = 0, activeConnections = 0)

    companion object {
        fun isAvailable(): Boolean = RustProxyBridge.isAvailable()
    }
}

private object RustProxyBridge {
    const val ACTIVE = 0
    const val ACCEPTED = 1
    const val BYTES_UP = 2
    const val BYTES_DOWN = 3
    const val TELEGRAM_CONNECTIONS = 4
    const val RELAY_CONNECTIONS = 5
    const val DENIED = 6
    const val INVALID_HANDSHAKES = 7
    const val UPSTREAM_FAILURES = 8
    const val REPLY_BYTES = 9
    const val COUNTER_COUNT = 10

    private val compatible: Boolean by lazy {
        try {
            System.loadLibrary("tgproxy_android")
            nativeAbiVersion() == 6
        } catch (_: LinkageError) {
            // Older/32-bit devices retain the Kotlin engine without a native library.
            false
        }
    }

    fun isAvailable(): Boolean = compatible

    fun ensureLoaded() {
        if (!compatible) throw EngineException(EngineFailureCode.RUST_UNAVAILABLE)
    }

    private external fun nativeAbiVersion(): Int
    external fun nativeStart(port: Int, maximum: Int, secretHigh: Long, secretLow: Long): Long
    external fun nativeStop(generation: Long)
    external fun nativeNetworkChanged(generation: Long)
    external fun nativeRefreshRoutes(generation: Long)
    external fun nativeSnapshot(generation: Long, counters: LongArray): Int
    external fun nativeAwaitActivity(generation: Long, known: Int): Int
}

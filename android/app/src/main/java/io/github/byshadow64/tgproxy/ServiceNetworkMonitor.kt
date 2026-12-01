package io.github.byshadow64.tgproxy

import android.content.Context
import android.net.ConnectivityManager

/** Service-owned default-network changes, without probes or changing Android's network selection. */
internal class ServiceNetworkMonitor(
    private val source: DefaultNetworkSource,
    private val changed: () -> Unit,
) {
    constructor(context: Context, changed: () -> Unit) : this(AndroidDefaultNetworkSource(
        context.applicationContext.getSystemService(ConnectivityManager::class.java)), changed)

    private var registration: DefaultNetworkSource.Listener? = null
    private var known = false
    private var network: Any? = null
    private var path: DefaultNetworkPath? = null
    private var transports: Set<Int>? = null

    @Synchronized fun start() {
        if (registration != null) return
        // Sampling before registration means its normal initial onAvailable callback
        // does not reset healthy sessions. A failed sample is only an unknown baseline.
        known = try { network = source.current(); true } catch (_: Exception) { network = null; false }
        val next = object : DefaultNetworkSource.Listener {
            override val observesPath = true

            override fun onAvailable(network: Any) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this) return@synchronized
                val replaced = this@ServiceNetworkMonitor.network != network
                val notify = known && replaced
                known = true
                this@ServiceNetworkMonitor.network = network
                if (replaced) clearPath()
                if (notify) changed()
            }

            override fun onLost(network: Any) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || !known || this@ServiceNetworkMonitor.network != network) return@synchronized
                this@ServiceNetworkMonitor.network = null
                clearPath()
                changed()
            }

            override fun onPathChanged(network: Any, path: DefaultNetworkPath) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || this@ServiceNetworkMonitor.network != network) return@synchronized
                val previous = this@ServiceNetworkMonitor.path
                this@ServiceNetworkMonitor.path = path
                if (previous != null && previous != path) changed()
            }

            override fun onTransportsChanged(network: Any, transports: Set<Int>) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || this@ServiceNetworkMonitor.network != network) return@synchronized
                val previous = this@ServiceNetworkMonitor.transports
                this@ServiceNetworkMonitor.transports = transports
                if (previous != null && previous != transports) changed()
            }
        }
        registration = next
        try { source.register(next) }
        catch (_: Exception) {
            registration = null; known = false; network = null
            clearPath()
            runCatching { source.unregister(next) }
        }
    }

    @Synchronized fun stop() {
        val previous = registration
        registration = null; known = false; network = null
        clearPath()
        if (previous != null) runCatching { source.unregister(previous) }
    }

    private fun clearPath() {
        path = null
        transports = null
    }
}

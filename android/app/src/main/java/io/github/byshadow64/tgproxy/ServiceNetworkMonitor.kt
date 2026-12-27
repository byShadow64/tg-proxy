package io.github.byshadow64.tgproxy

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import kotlinx.coroutines.delay
import java.net.Inet6Address
import java.net.InetAddress

internal enum class NetworkChange { REFRESH_ROUTES, RECONNECT_SESSIONS }

/** Service-owned default-network changes, without probes or changing Android's network selection. */
internal class ServiceNetworkMonitor(
    private val source: DefaultNetworkSource,
    private val changed: (NetworkChange) -> Unit,
) {
    constructor(context: Context, changed: (NetworkChange) -> Unit) : this(
        AndroidDefaultNetworkSource(
            context.applicationContext.getSystemService(ConnectivityManager::class.java),
            // Before API 29 the platform exposes device idle, but no UID network-block callback.
            legacyIdleContext = context.applicationContext.takeIf { Build.VERSION.SDK_INT < Build.VERSION_CODES.Q },
        ),
        changed,
    )

    private var registration: DefaultNetworkSource.Listener? = null
    private var generation = 0L
    private var known = false
    private var network: Any? = null
    private var path: DefaultNetworkPath? = null
    private var transports: Set<Int>? = null
    private var validated: Boolean? = null
    private var suspended = false
    private var blocked: Boolean? = null
    private var legacyIdle = false

    // Called in the service scope. A failed subscription must not leave the
    // listener blind to handoffs until the next process start.
    suspend fun startWithRetry(
        unavailable: () -> Unit,
        wait: suspend (Long) -> Unit = { delay(it) },
    ) {
        val run = synchronized(this) {
            if (start()) return
            generation
        }
        unavailable()
        for (pause in longArrayOf(1_000, 4_000, 16_000)) {
            wait(pause)
            synchronized(this) {
                if (generation != run || start()) return
            }
        }
    }

    @Synchronized fun start(): Boolean {
        if (registration != null) return true
        // Keep the first known network across registration failures. A new
        // sample after a retry may already be on the other side of a handoff.
        val retry = known
        val original = network
        try {
            network = source.current()
            known = true
        } catch (_: Exception) {
            // A failed sample is not a disconnect.
        }
        val hadBaseline = known
        val baseline = if (retry) original else network
        var registering = true
        val next = object : DefaultNetworkSource.Listener {
            override val observesPath = true

            override fun onAvailable(network: Any) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this) return@synchronized
                val replaced = this@ServiceNetworkMonitor.network != network
                val notify = !registering && known && replaced
                known = true
                this@ServiceNetworkMonitor.network = network
                if (replaced) clearPath()
                if (notify) changed(NetworkChange.RECONNECT_SESSIONS)
            }

            override fun onLost(network: Any) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || !known || this@ServiceNetworkMonitor.network != network) return@synchronized
                this@ServiceNetworkMonitor.network = null
                clearPath()
                if (!registering) changed(NetworkChange.RECONNECT_SESSIONS)
            }

            override fun onPathChanged(network: Any, path: DefaultNetworkPath) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || this@ServiceNetworkMonitor.network != network) return@synchronized
                val previous = this@ServiceNetworkMonitor.path
                this@ServiceNetworkMonitor.path = path
                if (previous != null && previous != path) {
                    // A socket cannot keep using an address removed from the same interface.
                    // Additions, prefix changes and DNS changes alone leave its source intact.
                    val addresses = path.addresses.mapTo(mutableSetOf()) { it.first }
                    val retainedIpv6 = previous.addresses.any { (address, _) ->
                        address is Inet6Address && address.isUsableSource() && address in addresses
                    }
                    val sourceRemoved = previous.addresses.any { (address, _) ->
                        address.isUsableSource() && address !in addresses &&
                            // Aging temporary addresses must not reset other healthy connections.
                            (address !in previous.temporaryIpv6 || !retainedIpv6)
                    }
                    changed(if (previous.interfaceName != path.interfaceName || sourceRemoved) NetworkChange.RECONNECT_SESSIONS
                        else NetworkChange.REFRESH_ROUTES)
                }
            }

            override fun onCapabilitiesChanged(
                network: Any, transports: Set<Int>, validated: Boolean, suspended: Boolean,
            ) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || this@ServiceNetworkMonitor.network != network) return@synchronized
                val previousTransports = this@ServiceNetworkMonitor.transports
                val recovered = !suspended && (this@ServiceNetworkMonitor.suspended ||
                    (this@ServiceNetworkMonitor.validated == false && validated))
                this@ServiceNetworkMonitor.transports = transports
                this@ServiceNetworkMonitor.validated = validated
                this@ServiceNetworkMonitor.suspended = suspended
                // A temporary signal loss can leave validation and established sockets intact.
                // Reconnect already clears failed routes, so act only once per platform update.
                if (previousTransports != null && previousTransports != transports) changed(NetworkChange.RECONNECT_SESSIONS)
                else if (recovered) changed(NetworkChange.REFRESH_ROUTES)
            }

            override fun onBlockedStatusChanged(network: Any, blocked: Boolean) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this || this@ServiceNetworkMonitor.network != network) return@synchronized
                val previous = this@ServiceNetworkMonitor.blocked
                this@ServiceNetworkMonitor.blocked = blocked
                // System policy can interrupt sockets while the default network itself stays available.
                if (previous == true && !blocked) changed(NetworkChange.RECONNECT_SESSIONS)
            }

            override fun onLegacyIdleChanged(idle: Boolean) = synchronized(this@ServiceNetworkMonitor) {
                if (registration !== this) return@synchronized
                val recovered = legacyIdle && !idle
                legacyIdle = idle
                if (recovered && network != null) changed(NetworkChange.RECONNECT_SESSIONS)
            }
        }
        registration = next
        try { source.register(next) }
        catch (_: Exception) {
            registration = null; known = hadBaseline; network = baseline; legacyIdle = false
            clearPath()
            runCatching { source.unregister(next) }
            return false
        }
        registering = false
        if (hadBaseline && baseline != network) changed(NetworkChange.RECONNECT_SESSIONS)
        return true
    }

    @Synchronized fun stop() {
        generation++
        val previous = registration
        registration = null; known = false; network = null; legacyIdle = false
        clearPath()
        if (previous != null) runCatching { source.unregister(previous) }
    }

    private fun clearPath() {
        path = null
        transports = null
        validated = null
        suspended = false
        blocked = null
    }
}

private fun InetAddress.isUsableSource(): Boolean =
    !isAnyLocalAddress && !isLoopbackAddress && !isLinkLocalAddress && !isMulticastAddress

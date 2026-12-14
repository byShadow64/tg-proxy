package io.github.byshadow64.tgproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.PowerManager
import android.system.OsConstants
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet6Address
import java.net.InetAddress
import java.util.IdentityHashMap

/** Default-network presence only. AVAILABLE does not claim that Telegram or the internet is reachable. */
enum class ConnectionAvailability { UNKNOWN, AVAILABLE, OFFLINE }

internal data class DefaultNetworkPath(
    val interfaceName: String?,
    val addresses: Set<Pair<InetAddress, Int>>,
    val dnsServers: List<InetAddress>,
    val privateDnsActive: Boolean,
    val privateDnsServer: String?,
    val routes: Set<RouteInfo>,
    val temporaryIpv6: Set<InetAddress> = emptySet(),
)

/** The source has no network probes; tokens identify successive platform default networks. */
internal interface DefaultNetworkSource {
    interface Listener {
        val observesPath: Boolean get() = false
        fun onAvailable(network: Any)
        fun onLost(network: Any)
        fun onPathChanged(network: Any, path: DefaultNetworkPath) {}
        fun onCapabilitiesChanged(network: Any, transports: Set<Int>, validated: Boolean, suspended: Boolean) {}
        fun onBlockedStatusChanged(network: Any, blocked: Boolean) {}
        fun onLegacyIdleChanged(idle: Boolean) {}
    }
    fun current(): Any?
    fun register(listener: Listener)
    fun unregister(listener: Listener)
}

/** Activity-owned observer; stopping the UI never stops the proxy or changes its routes. */
internal class ConnectionMonitor internal constructor(private val source: DefaultNetworkSource) {
    constructor(context: Context) : this(AndroidDefaultNetworkSource(
        context.applicationContext.getSystemService(ConnectivityManager::class.java)))

    private val mutable = MutableStateFlow(ConnectionAvailability.UNKNOWN)
    val state = mutable.asStateFlow()
    private var registration: DefaultNetworkSource.Listener? = null
    private var currentNetwork: Any? = null

    @Synchronized fun start() {
        if (registration != null) return
        var receivedEvent = false
        val next = object : DefaultNetworkSource.Listener {
            override fun onAvailable(network: Any) = synchronized(this@ConnectionMonitor) {
                if (registration !== this) return@synchronized
                receivedEvent = true
                currentNetwork = network
                mutable.value = ConnectionAvailability.AVAILABLE
            }

            override fun onLost(network: Any) = synchronized(this@ConnectionMonitor) {
                if (registration !== this) return@synchronized
                receivedEvent = true
                // Android can deliver the old network's loss after its replacement is available.
                if (currentNetwork != null && currentNetwork != network) return@synchronized
                // Do not query synchronous platform state from a callback: activeNetwork
                // may still name the network just lost. Wait for a replacement's callback.
                currentNetwork = null
                mutable.value = ConnectionAvailability.OFFLINE
            }
        }
        registration = next
        try {
            source.register(next)
        } catch (_: Exception) {
            registration = null
            currentNetwork = null
            mutable.value = ConnectionAvailability.UNKNOWN
            runCatching { source.unregister(next) }
            return
        }
        // A source may invoke a callback synchronously during registration. Its newer
        // observation must not be overwritten by a startup snapshot.
        if (!receivedEvent) sampleCurrent()
    }

    @Synchronized fun stop() {
        val previous = registration
        registration = null // Retire first; unregister can race an already queued callback.
        currentNetwork = null
        mutable.value = ConnectionAvailability.UNKNOWN
        if (previous != null) runCatching { source.unregister(previous) }
    }

    /** Initial snapshot only; callbacks use their ordered observations, without synchronous queries. */
    private fun sampleCurrent() {
        try {
            currentNetwork = source.current()
            mutable.value = if (currentNetwork == null) ConnectionAvailability.OFFLINE else ConnectionAvailability.AVAILABLE
        } catch (_: Exception) {
            currentNetwork = null
            mutable.value = ConnectionAvailability.UNKNOWN
        }
    }
}

internal class AndroidDefaultNetworkSource(
    private val manager: ConnectivityManager,
    private val legacyIdleContext: Context? = null,
) : DefaultNetworkSource {
    private class Registration(val networkCallback: ConnectivityManager.NetworkCallback) {
        var idleReceiver: BroadcastReceiver? = null
    }

    private val callbacks = IdentityHashMap<DefaultNetworkSource.Listener, Registration>()
    override fun current(): Any? = manager.activeNetwork

    @Synchronized override fun register(listener: DefaultNetworkSource.Listener) {
        check(!callbacks.containsKey(listener))
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = listener.onAvailable(network)
            override fun onLost(network: Network) = listener.onLost(network)
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (!listener.observesPath) return
                val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    properties.isPrivateDnsActive to properties.privateDnsServerName
                } else false to null
                val linkAddresses = properties.linkAddresses
                listener.onPathChanged(network, DefaultNetworkPath(
                    properties.interfaceName,
                    linkAddresses.map { it.address to it.prefixLength }.toSet(),
                    properties.dnsServers.toList(),
                    privateDns.first, privateDns.second,
                    properties.routes.toSet(),
                    linkAddresses.mapNotNullTo(mutableSetOf()) {
                        it.address.takeIf { address -> address is Inet6Address && it.flags and OsConstants.IFA_F_TEMPORARY != 0 }
                    },
                ))
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!listener.observesPath) return
                listener.onCapabilitiesChanged(
                    network,
                    routingTransports.filter(capabilities::hasTransport).toSet(),
                    validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    suspended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                )
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (listener.observesPath) listener.onBlockedStatusChanged(network, blocked)
            }
        }
        val registration = Registration(callback)
        callbacks[listener] = registration
        try { manager.registerDefaultNetworkCallback(callback) }
        catch (failure: Exception) {
            callbacks.remove(listener)
            runCatching { manager.unregisterNetworkCallback(callback) }
            throw failure
        }
        val context = legacyIdleContext ?: return
        val power = context.getSystemService(PowerManager::class.java) ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) {
                    listener.onLegacyIdleChanged(power.isDeviceIdleMode)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (_: Exception) {
            // An unavailable idle broadcast must not disable default-network monitoring.
            return
        }
        registration.idleReceiver = receiver
        listener.onLegacyIdleChanged(power.isDeviceIdleMode)
    }

    @Synchronized override fun unregister(listener: DefaultNetworkSource.Listener) {
        val registration = callbacks.remove(listener) ?: return
        try {
            manager.unregisterNetworkCallback(registration.networkCallback)
        } finally {
            registration.idleReceiver?.let { legacyIdleContext?.unregisterReceiver(it) }
        }
    }

    private companion object {
        val routingTransports = listOf(
            NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET,
            NetworkCapabilities.TRANSPORT_BLUETOOTH,
        )
    }
}

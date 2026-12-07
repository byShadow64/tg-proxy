package io.github.byshadow64.tgproxy

import android.net.NetworkCapabilities
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class ServiceNetworkMonitorTest {
    private class Source : DefaultNetworkSource {
        var network: Any? = Any()
        var failSample = false
        var failRegistration = false
        var duringRegistration: ((DefaultNetworkSource.Listener) -> Unit)? = null
        val callbacks = mutableListOf<DefaultNetworkSource.Listener>()
        val removed = mutableListOf<DefaultNetworkSource.Listener>()
        override fun current(): Any? { check(!failSample); return network }
        override fun register(listener: DefaultNetworkSource.Listener) {
            callbacks += listener; duringRegistration?.invoke(listener); check(!failRegistration)
        }
        override fun unregister(listener: DefaultNetworkSource.Listener) { removed += listener }
        val callback get() = callbacks.last()
    }

    @Test fun startupAndRepeatedAvailabilityDoNotResetHealthySessions() {
        val source = Source()
        var changes = 0
        val monitor = ServiceNetworkMonitor(source) { changes++ }
        source.duringRegistration = { it.onAvailable(source.network!!) }
        repeat(5) { monitor.start() }
        repeat(5) { source.callback.onAvailable(source.network!!) }
        assertEquals(0, changes)
        assertEquals(1, source.callbacks.size)
    }

    @Test fun replacementResetsOnceAndLateLossOfOldNetworkIsIgnored() {
        val source = Source(); val old = source.network!!; val replacement = Any()
        var changes = 0
        ServiceNetworkMonitor(source) { changes++ }.start()
        source.callback.onAvailable(replacement)
        source.callback.onLost(old)
        source.callback.onAvailable(replacement)
        assertEquals(1, changes)
    }

    @Test fun lossThenReturnOfSameNetworkResetsBothTransitions() {
        val source = Source(); val old = source.network!!
        var changes = 0
        ServiceNetworkMonitor(source) { changes++ }.start()
        source.callback.onLost(old)
        source.callback.onLost(old)
        assertEquals(1, changes)
        source.callback.onAvailable(old)
        assertEquals(2, changes)
    }

    @Test fun initiallyOfflineSessionsAreRetiredWhenNetworkArrives() {
        val source = Source().apply { network = null }
        var changes = 0
        ServiceNetworkMonitor(source) { changes++ }.start()
        assertEquals(0, changes)
        source.callback.onAvailable(Any())
        assertEquals(1, changes)
    }

    @Test fun unknownBaselineDoesNotInventAnInitialTransition() {
        val source = Source().apply { failSample = true }
        var changes = 0
        ServiceNetworkMonitor(source) { changes++ }.start()
        val first = Any()
        source.callback.onLost(Any())
        source.callback.onAvailable(first)
        assertEquals(0, changes)
        source.callback.onLost(first)
        assertEquals(1, changes)
    }

    @Test fun stopAndPreviousRegistrationCannotResetANewRun() {
        val source = Source(); var changes = 0
        val monitor = ServiceNetworkMonitor(source) { changes++ }
        monitor.start(); val retired = source.callback
        monitor.stop(); monitor.stop()
        retired.onAvailable(Any()); retired.onLost(source.network!!)
        monitor.start()
        retired.onAvailable(Any()); retired.onLost(source.network!!)
        assertEquals(0, changes)
        assertEquals(1, source.removed.size)
        source.callback.onAvailable(Any())
        assertEquals(1, changes)
    }

    @Test fun registrationFailureRetiresPartialCallbacksAndCanBeRetried() {
        val source = Source().apply { failRegistration = true }; var changes = 0
        val monitor = ServiceNetworkMonitor(source) { changes++ }
        monitor.start()
        source.callback.onAvailable(Any())
        assertEquals(0, changes)
        assertEquals(1, source.removed.size)
        source.failRegistration = false
        monitor.start()
        source.callback.onAvailable(Any())
        assertEquals(1, changes)
    }

    @Test fun sameWifiAddressAdditionsAndDnsChangesRefreshRoutesWithoutReconnecting() {
        val source = Source()
        val network = source.network!!
        val changes = mutableListOf<NetworkChange>()
        ServiceNetworkMonitor(source) { changes.add(it) }.start()
        val callback = source.callback
        assertTrue(callback.observesPath)
        val path = DefaultNetworkPath("wlan0", emptySet(), listOf(
            InetAddress.getByAddress(byteArrayOf(9, 9, 9, 9)),
            InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
        ), false, null, emptySet())
        callback.onPathChanged(network, path)
        callback.onAvailable(network)
        callback.onPathChanged(network, path.copy())
        assertTrue(changes.isEmpty())

        val reordered = path.copy(dnsServers = path.dnsServers.reversed())
        callback.onPathChanged(network, reordered)
        repeat(30) { callback.onPathChanged(network, reordered) }
        val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0x20; this[1] = 1; this[15] = 2 })
        val updated = reordered.copy(addresses = setOf(ipv6 to 64), privateDnsActive = true)
        callback.onPathChanged(network, updated)
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES, NetworkChange.REFRESH_ROUTES), changes)
        callback.onPathChanged(network, updated.copy(interfaceName = "tun0"))
        assertEquals(NetworkChange.RECONNECT_SESSIONS, changes.last())
        assertEquals(3, changes.size)
    }

    @Test fun changingTheSourceAddressOnTheSameWifiReconnectsOnce() {
        val source = Source()
        val network = source.network!!
        val changes = mutableListOf<NetworkChange>()
        ServiceNetworkMonitor(source) { changes.add(it) }.start()
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val nextIpv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
        val linkLocal = InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xfe.toByte(); this[1] = 0x80.toByte(); this[15] = 1 })
        val path = DefaultNetworkPath("wlan0", setOf(ipv4 to 24, linkLocal to 64), emptyList(), false, null, emptySet())
        source.callback.onPathChanged(network, path)
        val prefixOnly = path.copy(addresses = setOf(ipv4 to 25))
        source.callback.onPathChanged(network, prefixOnly)
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES), changes)

        val newAddress = path.copy(addresses = setOf(nextIpv4 to 24))
        source.callback.onPathChanged(network, newAddress)
        source.callback.onPathChanged(network, newAddress)
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES, NetworkChange.RECONNECT_SESSIONS), changes)
    }

    @Test fun anExpiringPrivacyAddressAloneKeepsHealthySessionsButLossOfIpv6Reconnects() {
        val source = Source()
        val network = source.network!!
        val changes = mutableListOf<NetworkChange>()
        ServiceNetworkMonitor(source) { changes.add(it) }.start()
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val stable = InetAddress.getByName("2001:db8::1")
        val privacy = InetAddress.getByName("2001:db8::2")
        val path = DefaultNetworkPath("wlan0", setOf(ipv4 to 24, stable to 64, privacy to 64), emptyList(),
            false, null, emptySet(), temporaryIpv6 = setOf(privacy))
        source.callback.onPathChanged(network, path)
        source.callback.onPathChanged(network, path.copy(addresses = setOf(ipv4 to 24, stable to 64), temporaryIpv6 = emptySet()))
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES), changes)

        source.callback.onPathChanged(network, path.copy(addresses = setOf(ipv4 to 24), temporaryIpv6 = emptySet()))
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES, NetworkChange.RECONNECT_SESSIONS), changes)
    }

    @Test fun wifiBecomingValidatedOnTheSameHandleRetriesRoutesOnce() {
        val source = Source()
        val network = source.network!!
        val changes = mutableListOf<NetworkChange>()
        val monitor = ServiceNetworkMonitor(source) { changes.add(it) }
        monitor.start()
        val callback = source.callback
        callback.onValidationChanged(network, false)
        callback.onValidationChanged(Any(), true)
        assertTrue(changes.isEmpty())
        repeat(5) { callback.onValidationChanged(network, true) }
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES), changes)
        callback.onLost(network)
        callback.onValidationChanged(network, false)
        callback.onValidationChanged(network, true)
        monitor.stop()
        assertEquals(listOf(NetworkChange.REFRESH_ROUTES, NetworkChange.RECONNECT_SESSIONS), changes)
    }

    @Test fun networkAccessRecoveryRetiresOldSessionsOnlyAfterAnObservedBlock() {
        val source = Source()
        val network = source.network!!
        val changes = mutableListOf<NetworkChange>()
        ServiceNetworkMonitor(source) { changes.add(it) }.start()
        val callback = source.callback
        callback.onBlockedStatusChanged(network, false)
        callback.onBlockedStatusChanged(network, true)
        callback.onBlockedStatusChanged(network, true)
        callback.onBlockedStatusChanged(Any(), false)
        assertTrue(changes.isEmpty())

        repeat(5) { callback.onBlockedStatusChanged(network, false) }
        assertEquals(listOf(NetworkChange.RECONNECT_SESSIONS), changes)
    }

    @Test fun oldBlockDoesNotCarryAcrossNetworkChangesOrRegistrations() {
        val source = Source()
        val network = source.network!!
        val replacement = Any()
        val changes = mutableListOf<NetworkChange>()
        val monitor = ServiceNetworkMonitor(source) { changes.add(it) }
        monitor.start()
        val old = source.callback
        old.onBlockedStatusChanged(network, true)
        old.onAvailable(replacement)
        old.onBlockedStatusChanged(network, false)
        old.onBlockedStatusChanged(replacement, false)
        assertEquals(listOf(NetworkChange.RECONNECT_SESSIONS), changes)

        old.onBlockedStatusChanged(replacement, true)
        monitor.stop()
        source.network = replacement
        monitor.start()
        old.onBlockedStatusChanged(replacement, false)
        source.callback.onBlockedStatusChanged(replacement, false)
        assertEquals(1, changes.size)
    }

    @Test fun legacyIdleRecoveryRetiresOldSessionsOnceAndIgnoresRetiredCallbacks() {
        val source = Source()
        val changes = mutableListOf<NetworkChange>()
        val monitor = ServiceNetworkMonitor(source) { changes.add(it) }
        monitor.start()
        val old = source.callback
        old.onLegacyIdleChanged(false)
        old.onLegacyIdleChanged(true)
        old.onLegacyIdleChanged(true)
        assertTrue(changes.isEmpty())
        repeat(5) { old.onLegacyIdleChanged(false) }
        assertEquals(listOf(NetworkChange.RECONNECT_SESSIONS), changes)

        old.onLegacyIdleChanged(true)
        monitor.stop()
        monitor.start()
        old.onLegacyIdleChanged(false)
        source.callback.onLegacyIdleChanged(false)
        assertEquals(1, changes.size)
    }

    @Test fun sameHandleTransportChangeIsKeptSeparateFromUnrelatedOrStaleCallbacks() {
        val source = Source()
        val old = source.network!!
        val current = Any()
        val changes = mutableListOf<NetworkChange>()
        val monitor = ServiceNetworkMonitor(source) { changes.add(it) }
        monitor.start()
        val callback = source.callback
        val vpnWifi = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI)
        val vpnCell = setOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR)
        callback.onTransportsChanged(old, vpnWifi)
        callback.onTransportsChanged(Any(), vpnCell)
        assertTrue(changes.isEmpty())
        callback.onTransportsChanged(old, vpnCell)
        callback.onTransportsChanged(old, vpnCell)
        assertEquals(listOf(NetworkChange.RECONNECT_SESSIONS), changes)

        callback.onAvailable(current)
        callback.onTransportsChanged(old, vpnWifi)
        callback.onTransportsChanged(current, vpnWifi)
        assertEquals(2, changes.size)
        monitor.stop()
        callback.onTransportsChanged(current, vpnCell)
        assertEquals(2, changes.size)
    }
}

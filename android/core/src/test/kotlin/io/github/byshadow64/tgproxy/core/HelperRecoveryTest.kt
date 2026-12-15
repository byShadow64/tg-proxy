package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

class HelperRecoveryTest {
    private val first = "first-test-lease-".repeat(3)
    private val renewed = "second-test-lease-".repeat(3)

    private fun exercise(
        replies: List<String>, replacement: String? = null, managed: Boolean = true,
        stopAfterBusy: Boolean = false,
    ): List<EngineEvent> {
        val calls = mutableListOf<String>()
        val refreshes = CopyOnWriteArrayList<Boolean>()
        val events = CopyOnWriteArrayList<EngineEvent>()
        val success = replies.last() == "OK"
        TlsFixture.server(replies.size) { peer ->
            val reply = replies[calls.size]
            calls.add(readHelper(peer).toString(Charsets.UTF_8))
            assertEquals("kws2.web.telegram.org", readHelper(peer).toString(Charsets.US_ASCII))
            if (reply == "EOF") return@server
            writeHelper(peer, reply.toByteArray())
            if (reply == "OK") {
                assertEquals(64, readHelper(peer).size)
                writeHelper(peer, ByteArray(32))
            } else {
                // A failed attempt must already be closed, with no relay init to replay.
                try { assertEquals(-1, peer.getInputStream().read()) }
                catch (_: java.net.SocketException) { /* raw socket retired */ }
                catch (_: javax.net.ssl.SSLException) { /* no TLS close_notify */ }
            }
        }.use { server ->
            fun endpoint(token: String) = HelperSettings("127.0.0.1", server.port, TlsFixture.pin, token)
            val config = EngineConfig(freePort(), "41".repeat(16), endpoint(if (managed) "" else first))
            val provider = object : HelperConnectionProvider {
                override fun settings(cancelled: () -> Boolean) = endpoint(first)
                override fun refreshRejected(used: HelperSettings, expired: Boolean, cancelled: () -> Boolean): HelperSettings? {
                    refreshes.add(expired)
                    return replacement?.let { endpoint(it) }
                }
            }
            val proxy = if (managed) ProxyEngine(config, provider, events::add) else ProxyEngine(config, events::add)
            proxy.use { engine ->
                engine.start()
                Socket("127.0.0.1", config.port).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write(clientInit(hex(config.secretHex), TransportProtocol.INTERMEDIATE, 2))
                    if (stopAfterBusy) {
                        server.assertSuccess()
                        engine.stop()
                    }
                    if (success) assertEquals(32, client.getInputStream().exactly(32).size)
                    else assertEquals(-1, client.getInputStream().read())
                }
                await { events.any { it.code == EventCode.CONNECTION_CLOSED } }
                assertEquals(if (success) 1L else 0L, engine.snapshot().helperConnections)
                assertEquals(0L, engine.snapshot().directConnections)
                assertEquals(0L, engine.snapshot().relayConnections)
            }
            server.assertSuccess()
        }
        val expected = if (managed && replies.first() in listOf("EX", "NO")) listOf(replies.first() == "EX") else emptyList()
        assertEquals(expected, refreshes)
        assertEquals(if (replies.size == 1) listOf(first) else listOf(first, replacement ?: first), calls)
        return events
    }

    @Test fun busyRetriesOnceWithSameLeaseBeforeRelay() {
        val events = exercise(listOf("BZ", "OK"))
        assertEquals(1, events.count { it.code == EventCode.HELPER_BUSY_RETRY })
        assertTrue(events.indexOfFirst { it.code == EventCode.HELPER_BUSY_RETRY } <
            events.indexOfFirst { it.code == EventCode.ROUTE_CONNECTED })
        assertEquals(1, events.count { it.code == EventCode.ROUTE_CONNECTED })
        assertFalse(events.any { it.code == EventCode.HELPER_BUSY || it.code == EventCode.HELPER_REJECTED })
        val full = exercise(listOf("BZ", "BZ"))
        assertEquals(1, full.count { it.code == EventCode.HELPER_BUSY_RETRY })
        assertEquals(1, full.count { it.code == EventCode.HELPER_BUSY && it.stage == EngineStage.HELPER_AUTH })
        val unmanaged = exercise(listOf("BZ"), managed = false)
        assertEquals(1, unmanaged.count { it.code == EventCode.HELPER_BUSY })
        assertFalse(unmanaged.any { it.code == EventCode.HELPER_BUSY_RETRY })
    }

    @Test fun stopDuringBusyDelayDoesNotReconnectOrPublishFailure() {
        val events = exercise(listOf("BZ"), stopAfterBusy = true)
        assertFalse(events.any { it.code == EventCode.HELPER_BUSY || it.code == EventCode.UPSTREAM_UNAVAILABLE })
    }

    @Test fun managedRenewalCanRecoverButNeverRetriesAnotherRejectionOrIdenticalBearer() {
        for (code in listOf("EX", "NO")) {
            val events = exercise(listOf(code, "OK"), replacement = renewed)
            assertEquals(1, events.count { it.code == EventCode.ROUTE_CONNECTED })
            assertFalse(events.any { it.code == EventCode.HELPER_LEASE_EXPIRED || it.code == EventCode.HELPER_REJECTED })
        }
        assertEquals(1, exercise(listOf("NO"), replacement = first).count { it.code == EventCode.HELPER_REJECTED })
        assertEquals(1, exercise(listOf("NO")).count { it.code == EventCode.HELPER_REJECTED && it.stage == EngineStage.HELPER_AUTH })
        assertEquals(1, exercise(listOf("EX", "EX"), replacement = renewed).count { it.code == EventCode.HELPER_LEASE_EXPIRED })
        assertEquals(1, exercise(listOf("EX"), managed = false).count { it.code == EventCode.HELPER_LEASE_EXPIRED })
    }

    @Test fun malformedResponseRouteRejectionAndEofAreDistinctAndDoNotRefresh() {
        for ((reply, code) in mapOf("RT" to EventCode.HELPER_ROUTE_REJECTED, "??" to EventCode.PROTOCOL_ERROR,
            "EOF" to EventCode.HELPER_DISCONNECTED)) {
            val events = exercise(listOf(reply))
            assertEquals(reply, 1, events.count { it.code == code && it.stage == EngineStage.HELPER_AUTH })
            assertFalse(events.any { it.code == EventCode.HELPER_REJECTED })
        }
    }
}

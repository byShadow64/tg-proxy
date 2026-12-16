package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

class SavedHelperProbeTest {
    private val saved = HelperSettings("127.0.0.1", fingerprintHex = "00".repeat(32), token = "")
    private val token = "local-probe-fixture-".repeat(2)
    private fun lease(port: Int, pin: String = TlsFixture.pin) = HelperSettings(saved.host, port, pin, token)

    private fun readAdmission(peer: Socket) {
        assertEquals(token, readHelper(peer).toString(Charsets.UTF_8))
        assertEquals("kws2.web.telegram.org", readHelper(peer).toString(Charsets.US_ASCII))
    }

    private fun assertClosedWithoutPayload(peer: Socket) {
        try { assertEquals(-1, peer.getInputStream().read()) }
        catch (_: SocketException) { /* raw socket retired */ }
        catch (_: SSLException) { /* TLS close_notify is not required */ }
    }

    @Test fun usesSignedEndpointAndStopsAtOkWithoutRelayInit() {
        TlsFixture.server { peer ->
            readAdmission(peer)
            writeHelper(peer, "OK".toByteArray())
            assertClosedWithoutPayload(peer)
        }.use { server ->
            SavedHelperProbe.verify(HelperConnectionProvider { lease(server.port) }, saved) { false }
            server.assertSuccess()
        }
    }

    @Test fun pinnedTlsMustSucceedBeforeAnyCredentials() {
        TlsFixture.server { peer -> assertClosedWithoutPayload(peer) }.use { server ->
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verify(HelperConnectionProvider { lease(server.port, saved.fingerprintHex) }, saved) { false }
            }
            assertEquals(EventCode.HELPER_PIN_MISMATCH, failure.code)
            server.assertSuccess()
        }
    }

    @Test fun leaseAloneCannotPassAdmission() {
        for ((reply, code) in mapOf("NO" to EventCode.HELPER_REJECTED, "RT" to EventCode.HELPER_ROUTE_REJECTED,
            "EX" to EventCode.HELPER_LEASE_EXPIRED, "??" to EventCode.PROTOCOL_ERROR)) {
            TlsFixture.server { peer ->
                readAdmission(peer)
                writeHelper(peer, reply.toByteArray())
                assertClosedWithoutPayload(peer)
            }.use { server ->
                val failure = assertThrows(SavedHelperProbeException::class.java) {
                    SavedHelperProbe.verify(HelperConnectionProvider { lease(server.port) }, saved) { false }
                }
                assertEquals(reply, code, failure.code)
                server.assertSuccess()
            }
        }
    }

    @Test fun registryFailureIsPreservedButUnexpectedFailureCannotLeakDetails() {
        val denied = assertThrows(RegistryException::class.java) {
            SavedHelperProbe.verify(HelperConnectionProvider { throw RegistryException(RegistryFailureCode.DEVICE_DENIED) },
                saved) { false }
        }
        assertEquals(RegistryFailureCode.DEVICE_DENIED, denied.code)
        val failure = assertThrows(SavedHelperProbeException::class.java) {
            SavedHelperProbe.verify(HelperConnectionProvider { error(token) }, saved) { false }
        }
        assertEquals(EventCode.UPSTREAM_UNAVAILABLE.name, failure.message)
        assertNull(failure.cause)
    }

    @Test fun cancelledBeforeOrDuringLeaseNeverStartsHandshake() {
        val stopped = AtomicBoolean(true)
        val provider = HelperConnectionProvider { cancelled ->
            assertFalse(stopped.getAndSet(true))
            assertTrue(cancelled())
            saved
        }
        for (alreadyStopped in listOf(true, false)) {
            stopped.set(alreadyStopped)
            val failure = assertThrows(RegistryException::class.java) {
                SavedHelperProbe.verify(provider, saved, stopped::get)
            }
            assertEquals(RegistryFailureCode.CANCELLED, failure.code)
            assertTrue(stopped.get())
        }
    }

    @Test fun cancellationClosesStalledAuthAndDoesNotReportNetworkFailure() {
        val stopped = AtomicBoolean()
        TlsFixture.server { peer ->
            readAdmission(peer)
            stopped.set(true)
            assertClosedWithoutPayload(peer)
        }.use { server ->
            val failure = assertThrows(RegistryException::class.java) {
                SavedHelperProbe.verify(HelperConnectionProvider { lease(server.port) }, saved, stopped::get)
            }
            assertEquals(RegistryFailureCode.CANCELLED, failure.code)
            server.assertSuccess()
        }
    }

    @Test fun leaseAndStalledAuthShareTheSameEightSecondDeadline() {
        val now = AtomicLong()
        TlsFixture.server { peer ->
            readAdmission(peer)
            now.set(TimeUnit.SECONDS.toNanos(8))
            assertClosedWithoutPayload(peer)
        }.use { server ->
            val provider = HelperConnectionProvider {
                now.set(TimeUnit.SECONDS.toNanos(7))
                lease(server.port)
            }
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verify(provider, saved, now::get) { false }
            }
            assertEquals(EventCode.TIMEOUT, failure.code)
            server.assertSuccess()
        }
    }
}

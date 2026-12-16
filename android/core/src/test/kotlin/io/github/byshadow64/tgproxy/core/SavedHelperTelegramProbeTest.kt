package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/** Synthetic Helper and Telegram endpoint on loopback. No public credentials or service. */
class SavedHelperTelegramProbeTest {
    private val saved = HelperSettings("127.0.0.1", fingerprintHex = "00".repeat(32), token = "")
    private val token = "local-probe-fixture-".repeat(2)
    private fun lease(port: Int, pin: String = TlsFixture.pin) = HelperSettings(saved.host, port, pin, token)

    private fun admission(peer: Socket, result: String = "OK") {
        assertEquals(token, readHelper(peer).toString(Charsets.UTF_8))
        assertEquals("kws2.web.telegram.org", readHelper(peer).toString(Charsets.US_ASCII))
        writeHelper(peer, result.toByteArray(Charsets.US_ASCII))
    }

    private fun request(peer: Socket): Pair<ByteArray, StreamCipher> {
        admission(peer)
        val init = readHelper(peer)
        assertEquals(64, init.size)
        val up = StreamCipher(init.copyOfRange(8, 40), init.copyOfRange(40, 56))
        val plain = up.update(init)
        assertTrue((56..59).all { plain[it] == 0xdd.toByte() })
        assertEquals(2, ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).getShort(60).toInt())
        val packet = ByteBuffer.wrap(up.update(readHelper(peer))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44, packet.remaining())
        assertEquals(40, packet.int)
        assertEquals(0L, packet.long)
        val messageId = packet.long
        assertTrue(messageId != 0L && (messageId and 3L) == 0L)
        assertEquals(20, packet.int)
        assertEquals(0xbe7e8ef1.toInt(), packet.int)
        val nonce = ByteArray(16).also { packet.get(it) }
        val reverse = init.copyOfRange(8, 56).reversedArray()
        return nonce to StreamCipher(reverse.copyOfRange(0, 32), reverse.copyOfRange(32, 48))
    }

    private fun response(nonce: ByteArray, padding: Int = 0): ByteBuffer =
        ByteBuffer.allocate(88 + padding).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(84 + padding).putLong(0L).putLong(1L).putInt(64)
            .putInt(0x05162463).put(nonce).put(ByteArray(16) { 7 })
            .put(8.toByte()).put(ByteArray(8) { 1 }).put(ByteArray(3))
            .putInt(0x1cb5c415).putInt(1).putLong(123L).put(ByteArray(padding) { 2 })

    private fun assertClosedWithoutMoreRequests(peer: Socket) {
        try { assertEquals(-1, peer.getInputStream().read()) }
        catch (_: SocketException) { /* raw socket retired */ }
        catch (_: SSLException) { /* close_notify not required */ }
    }

    @Test fun fragmentedReplyAndTransportPaddingPassButReplayingThePreviousNonceFails() {
        var previous: ByteArray? = null
        TlsFixture.server(2) { peer ->
            val (nonce, down) = request(peer)
            val old = previous
            if (old != null) assertFalse(old.contentEquals(nonce))
            val encrypted = down.update(response(old ?: nonce, padding = 15).array())
            previous = nonce
            writeHelper(peer, encrypted.copyOfRange(0, 2))
            writeHelper(peer, encrypted.copyOfRange(2, 31))
            writeHelper(peer, encrypted.copyOfRange(31, encrypted.size))
            assertClosedWithoutMoreRequests(peer)
        }.use { server ->
            val leases = AtomicInteger()
            val provider = HelperConnectionProvider { leases.incrementAndGet(); lease(server.port) }
            SavedHelperProbe.verifyTelegram(provider, saved) { false }
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verifyTelegram(provider, saved) { false }
            }
            assertEquals(EventCode.PROTOCOL_ERROR, failure.code)
            assertEquals(2, leases.get())
            server.assertSuccess()
        }
    }

    @Test fun malformedEnvelopeConstructorOrVectorIsNeverSuccess() {
        val variants = listOf<(ByteBuffer) -> Unit>(
            { it.putInt(0, Int.MAX_VALUE) }, { it.putLong(4, 1L) }, { it.putLong(12, 2L) },
            { it.putInt(20, 128) }, { it.putInt(24, 0) }, { it.put(60, 120.toByte()) },
            { it.putInt(72, 0) }, { it.putInt(76, Int.MAX_VALUE) },
        )
        for (mutate in variants) {
            TlsFixture.server { peer ->
                val (nonce, down) = request(peer)
                writeHelper(peer, down.update(response(nonce).also(mutate).array()))
                assertClosedWithoutMoreRequests(peer)
            }.use { server ->
                val failure = assertThrows(SavedHelperProbeException::class.java) {
                    SavedHelperProbe.verifyTelegram(HelperConnectionProvider { lease(server.port) }, saved) { false }
                }
                assertEquals(EventCode.PROTOCOL_ERROR, failure.code)
                assertNull(failure.cause)
                server.assertSuccess()
            }
        }
    }

    @Test fun admissionWithoutAnyTelegramResponseDoesNotPassOrRetry() {
        TlsFixture.server { peer -> request(peer) }.use { server ->
            val leases = AtomicInteger()
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verifyTelegram(HelperConnectionProvider {
                    leases.incrementAndGet()
                    lease(server.port)
                }, saved) { false }
            }
            assertEquals(EventCode.UPSTREAM_UNAVAILABLE, failure.code)
            assertEquals(1, leases.get())
            server.assertSuccess()
        }
    }

    @Test fun rejectedRouteStopsBeforeSendingAProbe() {
        TlsFixture.server { peer ->
            admission(peer, "RT")
            assertClosedWithoutMoreRequests(peer)
        }.use { server ->
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verifyTelegram(HelperConnectionProvider { lease(server.port) }, saved) { false }
            }
            assertEquals(EventCode.HELPER_ROUTE_REJECTED, failure.code)
            server.assertSuccess()
        }
    }

    @Test fun cancellationClosesSilentHelperAfterRequest() {
        val stopped = AtomicBoolean()
        TlsFixture.server { peer ->
            request(peer)
            stopped.set(true)
            assertClosedWithoutMoreRequests(peer)
        }.use { server ->
            val failure = assertThrows(RegistryException::class.java) {
                SavedHelperProbe.verifyTelegram(HelperConnectionProvider { lease(server.port) }, saved, stopped::get)
            }
            assertEquals(RegistryFailureCode.CANCELLED, failure.code)
            server.assertSuccess()
        }
    }

    @Test fun leaseAndPartialResponseShareOneDeadline() {
        val now = AtomicLong()
        TlsFixture.server { peer ->
            val (nonce, down) = request(peer)
            writeHelper(peer, down.update(response(nonce).array()).copyOf(39))
            now.set(TimeUnit.SECONDS.toNanos(8))
            assertClosedWithoutMoreRequests(peer)
        }.use { server ->
            val provider = HelperConnectionProvider {
                now.set(TimeUnit.SECONDS.toNanos(7))
                lease(server.port)
            }
            val failure = assertThrows(SavedHelperProbeException::class.java) {
                SavedHelperProbe.verifyTelegram(provider, saved, now::get) { false }
            }
            assertEquals(EventCode.TIMEOUT, failure.code)
            server.assertSuccess()
        }
    }
}

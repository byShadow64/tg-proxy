package io.github.byshadow64.tgproxy.core

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class LocalConnectionCheckTest {
    private val secret = "27".repeat(16)
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test fun helperStagesAreSpecificToTheCheckedSocket() {
        fun settings(port: Int) = HelperSettings("127.0.0.1", port, TlsFixture.pin, "test-".repeat(8))
        fun check(port: Int, expected: LocalConnectionCheck.Result) {
            val config = EngineConfig(freePort(), secret, settings(port))
            ProxyEngine(config).use { engine ->
                engine.start()
                assertEquals(expected, LocalConnectionCheck.check(config.port, secret, false) { false })
                assertEquals(0L, engine.snapshot().directConnections)
                assertEquals(0L, engine.snapshot().relayConnections)
            }
        }
        check(freePort(), LocalConnectionCheck.Result.HELPER_CONNECT)
        LocalServer { peer ->
            // End the connection as soon as the client starts its TLS handshake.
            assertTrue(peer.getInputStream().read() >= 0)
        }.use { server ->
            check(server.port, LocalConnectionCheck.Result.HELPER_TLS)
            server.assertSuccess()
        }
        TlsFixture.server { peer ->
            readHelper(peer); readHelper(peer)
            writeHelper(peer, "NO".toByteArray())
        }.use { server ->
            check(server.port, LocalConnectionCheck.Result.HELPER_ACCESS)
            server.assertSuccess()
        }
        TlsFixture.server { peer ->
            readHelper(peer); readHelper(peer)
            writeHelper(peer, "OK".toByteArray())
            readHelper(peer); readHelper(peer)
        }.use { server ->
            // The Helper accepted this request, but there was no Telegram reply.
            check(server.port, LocalConnectionCheck.Result.NO_REPLY)
            server.assertSuccess()
        }
    }

    @Test fun parallelHelperChecksDoNotShareFailureStages() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val next = java.util.concurrent.atomic.AtomicInteger()
        LocalServer { peer ->
            assertTrue(peer.getInputStream().read() >= 0)
        }.use { server ->
            val helper = HelperSettings("127.0.0.1", server.port, TlsFixture.pin, "token".repeat(8))
            val config = EngineConfig(freePort(), secret, helper)
            val provider = HelperConnectionProvider {
                if (next.getAndIncrement() == 0) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    throw RegistryException(RegistryFailureCode.NETWORK_UNAVAILABLE)
                }
                helper
            }
            ProxyEngine(config, provider).use { engine ->
                engine.start()
                val chat = FutureTask { LocalConnectionCheck.check(config.port, secret, false) { false } }
                thread(isDaemon = true) { chat.run() }
                try {
                    assertTrue(started.await(3, TimeUnit.SECONDS))
                    assertEquals(LocalConnectionCheck.Result.HELPER_TLS,
                        LocalConnectionCheck.check(config.port, secret, true) { false })
                } finally { release.countDown() }
                assertEquals(LocalConnectionCheck.Result.HELPER_ACCESS, chat.get(3, TimeUnit.SECONDS))
                server.assertSuccess()
            }
        }
    }

    @Test fun stoppedListenerAndCancellationAreDistinct() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        assertEquals(LocalConnectionCheck.Result.LOCAL_UNAVAILABLE, LocalConnectionCheck.check(port, secret, false) { false })
        assertEquals(LocalConnectionCheck.Result.CANCELLED, LocalConnectionCheck.check(port, secret, false) { true })
    }

    @Test fun bothClassesRequireTheirOwnNonceAndBoundedLength() {
        for (media in listOf(false, true)) for (mode in listOf("valid", "nonce", "oversize")) {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val client = FutureTask { LocalConnectionCheck.check(server.localPort, secret, media) { false } }
                thread(isDaemon = true) { client.run() }
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val input = DataInputStream(socket.getInputStream())
                    val init = ByteArray(64).also(input::readFully)
                    val key = Obfuscated2.secret(secret)
                    val h = requireNotNull(Obfuscated2.parse(init, key))
                    assertEquals(2, h.dc)
                    assertEquals(media, h.media)
                    val crypto = Obfuscated2.context(h, key, Obfuscated2.relayInit(h))
                    val request = crypto.clientDecrypt.update(ByteArray(44).also(input::readFully))
                    val packet = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(0L, packet.getLong(4))
                    assertEquals(0xbe7e8ef1.toInt(), packet.getInt(24))
                    val nonce = request.copyOfRange(28, 44)
                    if (mode == "nonce") nonce[0] = nonce[0].inc()
                    val reply = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(if (mode == "oversize") Int.MAX_VALUE else 76)
                        .putLong(0).putLong(1).putInt(56).putInt(0x05162463).put(nonce)
                        .put(ByteArray(16)).putInt(0x0301).putInt(0x1cb5c415).putInt(1).putLong(1)
                    val output = crypto.clientEncrypt.update(reply.array())
                    socket.getOutputStream().write(output, 0, 2)
                    socket.getOutputStream().write(output, 2, output.size - 2)
                    assertEquals(if (mode == "valid") LocalConnectionCheck.Result.REPLY else LocalConnectionCheck.Result.NO_REPLY,
                        client.get(3, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun cancellationAndTimeoutBothCloseASilentConnection() {
        for (cancel in listOf(true, false)) ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 3_000
            val stop = AtomicBoolean()
            val client = FutureTask {
                LocalConnectionCheck.check(server.localPort, secret, false, if (cancel) 10_000 else 600, stop::get)
            }
            thread(isDaemon = true) { client.run() }
            server.accept().use { socket ->
                socket.soTimeout = 3_000
                DataInputStream(socket.getInputStream()).readFully(ByteArray(108))
                stop.set(cancel)
                assertEquals(if (cancel) LocalConnectionCheck.Result.CANCELLED else LocalConnectionCheck.Result.NO_REPLY,
                    client.get(3, TimeUnit.SECONDS))
                assertEquals(-1, socket.getInputStream().read())
            }
        }
    }
}

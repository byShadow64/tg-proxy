package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HandshakeAndIdleTest {
    private val secret = "31".repeat(16)

    @Test fun queuedRequestWakesOnHelperReadyWithoutWaitingForAnotherClientPacket() {
        verifyQueuedRequest(hex("080000000102030405060708"))
    }

    @Test fun fragmentedRequestAndLookaheadByteReachHelperExactlyOnce() {
        // Two full pending blocks, the one-byte EOF probe, then the rest of the same packet.
        val packet = java.nio.ByteBuffer.allocate(2 * STREAM_CHUNK_BYTES + 12)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(2 * STREAM_CHUNK_BYTES + 8)
            .put(ByteArray(2 * STREAM_CHUNK_BYTES + 8) { it.toByte() }).array()
        verifyQueuedRequest(packet, forceLookahead = true)
    }

    private fun verifyQueuedRequest(first: ByteArray, forceLookahead: Boolean = false) {
        val init = clientInit(hex(secret), TransportProtocol.INTERMEDIATE, 2)
        val second = hex("04000000090a0b0c")
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(init.copyOfRange(8, 40) + hex(secret))
        val encrypt = StreamCipher(key, init.copyOfRange(40, 56)).also { it.skipInit() }
        val prefix = ByteArrayInputStream(init + encrypt.update(first))
        val suffix = ByteArrayInputStream(encrypt.update(second))
        val probe = CountDownLatch(1)
        val received = CountDownLatch(1)
        val maxProbeMs = AtomicInteger()
        val client = object : Socket() {
            private var readTimeout = 0
            override fun setTcpNoDelay(on: Boolean) = Unit
            override fun setSoTimeout(timeout: Int) { readTimeout = timeout }
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
            override fun getInputStream() = object : InputStream() {
                override fun read(): Int = error("Expected a bulk read")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (prefix.available() > 0) {
                        if (forceLookahead && prefix.available() == 12) {
                            assertEquals(1, length)
                            return prefix.read(bytes, offset, length).also { probe.countDown() }
                        }
                        if (forceLookahead && prefix.available() == 11) assertEquals("Read beyond the lookahead before setup", 0, readTimeout)
                        if (readTimeout == 1) maxProbeMs.accumulateAndGet(readTimeout, ::maxOf)
                        return prefix.read(bytes, offset, if (forceLookahead) minOf(length, 32 * 1024) else length)
                    }
                    // Report the requested socket wait without relying on scheduler timing.
                    if (readTimeout > 0) {
                        maxProbeMs.accumulateAndGet(readTimeout, ::maxOf)
                        probe.countDown()
                        throw SocketTimeoutException()
                    }
                    if (suffix.available() > 0) return suffix.read(bytes, offset, length)
                    received.await(3, TimeUnit.SECONDS)
                    return -1
                }
            }
        }
        val server = object : ServerSocket() {
            private var firstAccept = true
            override fun accept(): Socket {
                if (!firstAccept) return super.accept()
                firstAccept = false
                return client
            }
        }
        val token = "local-helper-test-".repeat(2)
        TlsFixture.server { peer ->
            assertEquals(token, readHelper(peer).toString(Charsets.UTF_8))
            readHelper(peer)
            assertTrue(probe.await(2, TimeUnit.SECONDS))
            writeHelper(peer, "OK".toByteArray())
            val relay = readHelper(peer)
            val decrypt = StreamCipher(relay.copyOfRange(8, 40), relay.copyOfRange(40, 56)).also { it.skipInit() }
            assertArrayEquals(first, decrypt.update(readHelper(peer)))
            assertArrayEquals(second, decrypt.update(readHelper(peer)))
            received.countDown()
        }.use { helper ->
            val config = EngineConfig(freePort(), secret, HelperSettings("127.0.0.1", helper.port, TlsFixture.pin, token))
            ProxyEngine(config, listenerSocket = { server }).use { engine ->
                engine.start()
                try {
                    helper.assertSuccess()
                    assertTrue("Queued bytes must not wait on a long socket read", maxProbeMs.get() in 1..5)
                    await { engine.snapshot().bytesUp == (first.size + second.size).toLong() }
                } finally { received.countDown() }
            }
        }
    }

    @Test fun emptyProbeIsQuietAndTruncatedHeadersNeverDialOrOccupyTheNextSlot() {
        val port = freePort()
        val events = CopyOnWriteArrayList<EngineEvent>()
        val dials = AtomicInteger()
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, _ ->
            dials.incrementAndGet()
            error("Incomplete client header")
        }
        val init = clientInit(hex(secret), TransportProtocol.INTERMEDIATE, 2)
        ProxyEngine(EngineConfig(port, secret, maxConnections = 1), connector, events::add).use { engine ->
            engine.start()
            for ((index, size) in listOf(0, 1, 63, 0).withIndex()) {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 2_000
                    if (size != 0) client.getOutputStream().write(init, 0, size)
                    client.shutdownOutput()
                    assertEquals(-1, client.getInputStream().read())
                }
                await { events.count { it.code == EventCode.CONNECTION_CLOSED } == index + 1 }
                assertEquals(0, engine.snapshot().activeConnections)
            }
            assertEquals(0, dials.get())
            val failures = events.filterNot { it.code in setOf(EventCode.STARTED, EventCode.CONNECTION_OPENED, EventCode.CONNECTION_CLOSED) }
            assertEquals(2, failures.size)
            assertTrue(failures.all { it.code == EventCode.INVALID_HANDSHAKE &&
                it.stage == EngineStage.CLIENT_HANDSHAKE && it.handshakeFailure == HandshakeFailure.INVALID_LENGTH })
        }
    }

    @Test fun resetOrReadTimeoutOnlyReportsAStartedClientHeaderOnce() {
        for (prefix in listOf(0, 7)) for (timeout in listOf(false, true)) {
            val input = SequenceInputStream(ByteArrayInputStream(ByteArray(prefix)), object : InputStream() {
                override fun read(): Int = if (timeout) throw SocketTimeoutException() else throw SocketException()
            })
            val client = object : Socket() {
                override fun getInputStream(): InputStream = input
                override fun setTcpNoDelay(on: Boolean) = Unit
                override fun setSoTimeout(timeout: Int) = Unit
            }
            val server = object : ServerSocket() {
                private var first = true
                override fun accept(): Socket {
                    if (!first) return super.accept()
                    first = false
                    return client
                }
            }
            val events = CopyOnWriteArrayList<EngineEvent>()
            ProxyEngine(EngineConfig(freePort(), secret), listenerSocket = { server }, listener = events::add).use { engine ->
                engine.start()
                await { events.any { it.code == EventCode.CONNECTION_CLOSED } }
                assertTrue(client.isClosed)
                assertEquals(0, engine.snapshot().activeConnections)
                val failures = events.filterNot { it.code in setOf(EventCode.STARTED, EventCode.CONNECTION_OPENED, EventCode.CONNECTION_CLOSED) }
                if (prefix == 0) assertTrue(failures.isEmpty()) else {
                    val failure = failures.single()
                    assertEquals(EngineStage.CLIENT_HANDSHAKE, failure.stage)
                    assertEquals(if (timeout) EventCode.TIMEOUT else EventCode.INVALID_HANDSHAKE, failure.code)
                    assertEquals(if (timeout) null else HandshakeFailure.INVALID_LENGTH, failure.handshakeFailure)
                }
            }
        }
    }

    @Test fun clientHeaderUsesOneDeadlineEvenWhenTheLastReadReturnsAllRemainingBytes() {
        val init = clientInit(hex(secret), TransportProtocol.INTERMEDIATE, 2)
        for (late in listOf(false, true)) {
            var now = 0L
            SessionIo(nanoTime = { now }).use { io ->
                val client = io.track(Socket())
                val input = object : ByteArrayInputStream(init + byteArrayOf(77)) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        assertEquals(if (offset == 0) HANDSHAKE_TIMEOUT_MS else 1, client.soTimeout)
                        val elapsed = if (offset > 0 && late) HANDSHAKE_TIMEOUT_MS else HANDSHAKE_TIMEOUT_MS - 1
                        now = TimeUnit.MILLISECONDS.toNanos(elapsed.toLong())
                        return super.read(bytes, offset, if (offset == 0) 1 else length)
                    }
                }
                if (late) {
                    assertThrows(SocketTimeoutException::class.java) { io.readClientInit(client, input) }
                    assertEquals(EngineStage.CLIENT_HANDSHAKE, io.failureStage)
                } else {
                    assertArrayEquals(init, io.readClientInit(client, input))
                    assertEquals(77, input.read())
                }
            }
        }
    }

    @Test fun watchdogWinsRacingReadWithoutASecondFinishTimeoutOrDial() {
        for (bytes in listOf(0, 64)) SessionIo().use { io ->
            val client = io.track(Socket())
            val input = object : ByteArrayInputStream(ByteArray(bytes)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    io.expire(Long.MAX_VALUE)
                    return super.read(buffer, offset, length)
                }
            }
            if (bytes == 0) assertNull(io.readClientInit(client, input))
            else assertThrows(SocketTimeoutException::class.java) { io.readClientInit(client, input) }
            assertTrue(client.isClosed)
            assertFalse(io.timedOut)
            assertEquals(EngineStage.CLIENT_HANDSHAKE, io.failureStage)
        }
    }

    @Test fun parserSeparatesWrongSecretAndMissingDcWithoutAcceptingEither() {
        for (protocol in TransportProtocol.entries) {
            val good = clientInit(hex(secret), protocol, 2)
            assertNull(Obfuscated2.inspect(good, hex(secret)).failure)
            assertEquals(HandshakeFailure.SECRET_OR_PROTOCOL, Obfuscated2.inspect(good, hex("32".repeat(16))).failure)
            assertEquals(HandshakeFailure.ZERO_DC, Obfuscated2.inspect(clientInit(hex(secret), protocol, 0), hex(secret)).failure)
            assertEquals(HandshakeFailure.RESERVED_DC, Obfuscated2.inspect(clientInit(hex(secret), protocol, Short.MIN_VALUE.toInt()), hex(secret)).failure)
            assertEquals(HandshakeFailure.INVALID_LENGTH, Obfuscated2.inspect(good.copyOf(63), hex(secret)).failure)
            assertEquals(HandshakeFailure.INVALID_LENGTH, Obfuscated2.inspect(good, ByteArray(17)).failure)
        }
    }

    @Test fun staleSecretRetriesNeverDialOrSendAnythingUpstream() {
        val dials = AtomicInteger(); val events = CopyOnWriteArrayList<EngineEvent>(); val port = freePort()
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, _ -> dials.incrementAndGet(); error("Unverified client must never reach upstream") }
        ProxyEngine(EngineConfig(port, secret), connector, events::add).use { engine ->
            engine.start()
            repeat(12) { index ->
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 1_000
                    val dc = if (index % 2 == 0) 2 else -4
                    client.getOutputStream().write(clientInit(hex("32".repeat(16)), TransportProtocol.entries[index % 3], dc))
                    assertEquals(-1, client.getInputStream().read())
                }
            }
            await { engine.snapshot().activeConnections == 0 }
            assertEquals(0, dials.get()); assertEquals(0L, engine.snapshot().bytesUp); assertEquals(0L, engine.snapshot().bytesDown)
            val rejected = events.filter { it.code == EventCode.INVALID_HANDSHAKE }
            assertEquals(12, rejected.size)
            assertTrue(events.none { it.code == EventCode.CLIENT_READY })
            assertTrue(rejected.all { it.handshakeFailure == HandshakeFailure.SECRET_OR_PROTOCOL && it.stage == EngineStage.CLIENT_HANDSHAKE && it.dc == null && it.routeStrategy == null })
        }
    }

    @Test fun noClientsMeansNoDialOrAutonomousMtProtoTraffic() {
        val dials = AtomicInteger(); val port = freePort()
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, _ -> dials.incrementAndGet(); error("No client") }
        ProxyEngine(EngineConfig(port, secret), connector).use { engine ->
            engine.start(); Thread.sleep(350)
            assertEquals(0, dials.get()); assertEquals(0L, engine.snapshot().totalConnections)
            assertEquals(0L, engine.snapshot().bytesUp); assertEquals(0L, engine.snapshot().bytesDown)
        }
    }

    @Test fun quietVerifiedClientSendsExactlyOneInitAndNoRepeatedForwarding() {
        val events = CopyOnWriteArrayList<EngineEvent>()
        val dials = AtomicInteger(); val sent = CopyOnWriteArrayList<ByteArray>(); val connected = CountDownLatch(1); val port = freePort()
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, io ->
            assertEquals(1, events.count { it.code == EventCode.CLIENT_READY && it.activeConnections == 1 })
            dials.incrementAndGet()
            object : BinaryTransport {
                override fun send(bytes: ByteArray) { sent += bytes.copyOf(); connected.countDown() }
                override fun receive(): ByteArray? { while (!io.closed) Thread.sleep(5); return null }
                override fun close() {}
            }
        }
        ProxyEngine(EngineConfig(port, secret), connector, events::add).use { engine ->
            engine.start()
            Socket("127.0.0.1", port).use { client ->
                client.getOutputStream().write(clientInit(hex(secret), TransportProtocol.PADDED_INTERMEDIATE, 2))
                assertTrue(connected.await(1, TimeUnit.SECONDS)); Thread.sleep(350)
                assertEquals(1, events.count { it.code == EventCode.CLIENT_READY })
                assertEquals(1, dials.get()); assertEquals(listOf(64), sent.map { it.size })
                assertEquals(0L, engine.snapshot().bytesUp); assertEquals(0L, engine.snapshot().bytesDown)
            }
            await { engine.snapshot().activeConnections == 0 }
        }
    }

    @Test fun officialTelegramSocketsOnlyAnswerIncomingPing() {
        for (domain in listOf("kws2.web.telegram.org", "kws4-1.web.telegram.org")) {
            LocalServer { peer ->
                serveUpgrade(peer)
                peer.getOutputStream().apply { write(wsFrame(9, byteArrayOf(7))); flush() }
                val pong = readClientWs(peer)
                assertEquals(10, pong.first)
                assertArrayEquals(byteArrayOf(7), pong.second)
                peer.getOutputStream().apply { write(wsFrame(2, byteArrayOf(42))); flush() }
            }.use { server ->
                SessionIo().use { io ->
                    val socket = io.track(Socket("127.0.0.1", server.port)).apply { soTimeout = 3_000 }
                    WebSocketTransport.upgrade(socket, domain, io, keepAliveClock = { 0L }).use { ws ->
                        assertFalse(ws.proactivePing)
                        assertEquals(Long.MAX_VALUE, ws.keepAliveDelayNanos(0L))
                        assertFalse(ws.claimKeepAlive(TimeUnit.MINUTES.toNanos(5)))
                        ws.keepAlive()
                        assertArrayEquals(byteArrayOf(42), ws.receive())
                    }
                }
                server.assertSuccess()
            }
        }
    }

    @Test fun websocketIdleKeepaliveHasSixByteWireBoundPerThirtySeconds() {
        val received = AtomicInteger()
        val clock = AtomicLong()
        val pongs = LinkedBlockingQueue<Unit>()
        val testThread = Thread.currentThread()
        LocalServer { socket ->
            serveUpgrade(socket)
            repeat(60) {
                val ping = readClientWs(socket)
                assertEquals(9, ping.first); assertEquals(0, ping.second.size)
                // Empty masked RFC6455 control frame: two header bytes and four mask bytes.
                received.addAndGet(6)
                socket.getOutputStream().apply { write(wsFrame(10, ByteArray(0))); flush() }
            }
            socket.shutdownOutput()
            assertEquals(-1, socket.getInputStream().read())
        }.use { server ->
            SessionIo().use { io ->
                val socket = io.track(Socket("127.0.0.1", server.port))
                val now = { clock.get().also { if (Thread.currentThread() !== testThread) pongs.offer(Unit) } }
                WebSocketTransport.upgrade(socket, "localhost", io, keepAliveClock = now).use { transport ->
                    assertTrue(transport.proactivePing)
                    val reader = FutureTask<ByteArray?> { transport.receive() }
                    Thread(reader).apply { isDaemon = true; start() }
                    assertFalse(transport.claimKeepAlive(TimeUnit.SECONDS.toNanos(29)))
                    assertEquals(TimeUnit.SECONDS.toNanos(1), transport.keepAliveDelayNanos(TimeUnit.SECONDS.toNanos(29)))
                    repeat(60) { index ->
                        val tick = TimeUnit.SECONDS.toNanos((index + 1L) * 30)
                        clock.set(tick)
                        assertEquals(0L, transport.keepAliveDelayNanos(tick))
                        assertTrue(transport.claimKeepAlive(tick)); assertFalse(transport.claimKeepAlive(tick))
                        transport.keepAlive()
                        assertNotNull(pongs.poll(2, TimeUnit.SECONDS))
                    }
                    assertNull(reader.get(2, TimeUnit.SECONDS))
                }
            }
            server.assertSuccess(); assertEquals(360, received.get())
        }
    }

    @Test fun websocketSilentPeerExpiresEvenWhenOutboundWritesAreActive() {
        val clock = AtomicLong()
        LocalServer { socket ->
            serveUpgrade(socket)
            val data = readClientWs(socket)
            assertEquals(2, data.first)
            assertArrayEquals(byteArrayOf(42), data.second)
            val ping = readClientWs(socket)
            assertEquals(9, ping.first)
            assertArrayEquals(ByteArray(0), ping.second)
            assertEquals(-1, socket.getInputStream().read())
        }.use { server ->
            SessionIo().use { io ->
                val socket = io.track(Socket("127.0.0.1", server.port))
                WebSocketTransport.upgrade(socket, "localhost", io, keepAliveClock = clock::get).use { transport ->
                    clock.set(TimeUnit.SECONDS.toNanos(29))
                    transport.send(byteArrayOf(42))
                    clock.set(TimeUnit.SECONDS.toNanos(30))
                    assertTrue(transport.claimKeepAlive(clock.get()))
                    transport.keepAlive()
                    assertEquals(TimeUnit.SECONDS.toNanos(15), transport.keepAliveDelayNanos(clock.get()))
                    assertEquals(TimeUnit.SECONDS.toNanos(1), transport.keepAliveDelayNanos(TimeUnit.SECONDS.toNanos(44)))
                    assertFalse(transport.claimKeepAlive(TimeUnit.SECONDS.toNanos(44)))
                    assertFalse(socket.isClosed)
                    assertFalse(transport.claimKeepAlive(TimeUnit.SECONDS.toNanos(45)))
                    assertTrue(socket.isClosed)
                }
            }
            server.assertSuccess()
        }
    }

    companion object {
        private fun await(predicate: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!predicate() && System.nanoTime() < end) Thread.sleep(5)
            assertTrue(predicate())
        }
    }
}

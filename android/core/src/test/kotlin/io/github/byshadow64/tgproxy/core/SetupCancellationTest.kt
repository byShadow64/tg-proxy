package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SetupCancellationTest {
    @Test fun stopUsesOneShortJoinBudgetWhenUpstreamCodeIgnoresInterruption() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<EngineEvent>()
        val lateSends = java.util.concurrent.atomic.AtomicInteger()
        val ownedIo = java.util.concurrent.atomic.AtomicReference<SessionIo>()
        val port = freePort()
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, io ->
            ownedIo.set(io); entered.countDown()
            // Native DNS and some third-party I/O can keep running after shutdownNow().
            while (release.count > 0) try { release.await() } catch (_: InterruptedException) {}
            object : BinaryTransport {
                override fun send(bytes: ByteArray) { lateSends.incrementAndGet() }
                override fun receive(): ByteArray? = null
                override fun close() { discarded.countDown() }
            }
        }
        ProxyEngine(EngineConfig(port, "28".repeat(16), maxConnections = 1), connector, events::add).use { engine ->
            try {
                engine.start()
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 1_000
                    client.getOutputStream().write(clientInit(hex("28".repeat(16)), TransportProtocol.INTERMEDIATE, 2))
                    assertTrue(entered.await(1, TimeUnit.SECONDS))
                    val start = System.nanoTime()
                    engine.stop()
                    assertTrue("Stop must not accumulate one-second waits on the Android main thread",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 900)
                    assertTrue(ownedIo.get().closed)
                    assertEquals(-1, client.getInputStream().read())
                    assertEquals(0, engine.snapshot().activeConnections)
                    assertEquals(EngineState.STOPPED, engine.snapshot().state)
                }
                // The lingering worker no longer owns the listener or a connection slot.
                engine.start()
                Socket("127.0.0.1", port).use {
                    await { engine.snapshot().activeConnections == 1 }
                    release.countDown()
                    assertTrue(discarded.await(1, TimeUnit.SECONDS))
                    assertEquals(0, lateSends.get())
                    assertFalse(events.any { event -> event.code == EventCode.ROUTE_CONNECTED })
                    assertEquals(EngineState.RUNNING, engine.snapshot().state)
                    assertEquals(1, engine.snapshot().activeConnections)
                }
            } finally {
                release.countDown()
                assertTrue(discarded.await(1, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun cachedUpstreamThatClosesBeforeAnyReplyIsInvalidatedWithoutReplayingPayload() {
        val handshake = ClientHandshake(2, false, TransportProtocol.INTERMEDIATE, ByteArray(48))
        val sent = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val closedUpstream = object : BinaryTransport {
            override fun send(bytes: ByteArray) { sent += bytes.size }
            override fun receive(): ByteArray? = null
            override fun close() {}
        }
        DirectRoutePlanner({ _, _ -> closedUpstream }).use { planner ->
            val oldPreference = planner.plan(handshake).first()
            planner.confirm(oldPreference)
            val port = freePort()
            val events = java.util.concurrent.CopyOnWriteArrayList<EngineEvent>()
            val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { h, io -> planner.connect(h, io) }
            ProxyEngine(EngineConfig(port, "25".repeat(16)), connector, events::add).use { engine ->
                engine.start()
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 1000
                    client.getOutputStream().write(clientInit(hex("25".repeat(16)), TransportProtocol.INTERMEDIATE, 2))
                    assertEquals(-1, client.getInputStream().read())
                }
                assertFalse(planner.plan(handshake).contains(oldPreference))
                assertEquals(listOf(64), sent)
                val failure = events.single { it.code == EventCode.UPSTREAM_UNAVAILABLE }
                assertEquals(EngineStage.FIRST_REPLY, failure.stage)
                assertEquals(2, failure.dc); assertFalse(failure.media)
                assertEquals(RouteStrategy.FIXED_IP, failure.routeStrategy)
            }
        }
    }

    @Test fun resetAfterRelayInitRetiresThePreferredRouteEvenBeforeTheFirstClientPacket() {
        val handshake = ClientHandshake(2, false, TransportProtocol.INTERMEDIATE, ByteArray(48))
        val sent = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val reset = object : BinaryTransport {
            override fun send(bytes: ByteArray) { sent += bytes.size }
            override fun receive(): ByteArray? = throw java.net.SocketException("Connection reset")
            override fun close() {}
        }
        DirectRoutePlanner({ _, _ -> reset }, useRelays = false).use { planner ->
            val preferred = planner.plan(handshake).last()
            planner.confirm(preferred)
            assertEquals(preferred, planner.plan(handshake).first())
            val config = EngineConfig(freePort(), "36".repeat(16))
            val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { h, io -> planner.connect(h, io) }
            ProxyEngine(config, connector).use { engine ->
                engine.start()
                Socket("127.0.0.1", config.port).use { client ->
                    client.soTimeout = 2_000
                    client.getOutputStream().write(clientInit(hex(config.secretHex), handshake.protocol, handshake.dc))
                    assertEquals(-1, client.getInputStream().read())
                }
                val remaining = planner.plan(handshake)
                assertFalse(remaining.contains(preferred))
                assertTrue(remaining.isNotEmpty())
                assertEquals(listOf(64), sent)
            }
        }
    }

    @Test fun clientCancellingAfterUploadDoesNotPenalizeAnUnansweredRoute() {
        verifyClientCancellation(media = false)
    }

    @Test fun mediaSeekCancelsOldRequestsAndReleasesSlotsWithoutCoolingTheRoute() {
        repeat(3) { verifyClientCancellation(media = true) }
    }

    @Test fun cancelledLocalQuickAckWriteDoesNotReportAnUpstreamFailure() {
        val writes = CountDownLatch(1)
        val listener = object : java.net.ServerSocket() {
            override fun accept(): Socket {
                val client = super.accept()
                return object : Socket() {
                    override fun setTcpNoDelay(on: Boolean) { client.tcpNoDelay = on }
                    override fun setSoTimeout(timeout: Int) { client.soTimeout = timeout }
                    override fun getInputStream() = client.getInputStream()
                    override fun getOutputStream() = object : java.io.OutputStream() {
                        override fun write(value: Int) {
                            writes.countDown()
                            throw java.net.SocketException("Loopback cancelled")
                        }
                    }
                    override fun close() { client.close(); super.close() }
                }
            }
        }
        val events = java.util.concurrent.CopyOnWriteArrayList<EngineEvent>()
        TlsFixture.server { peer ->
            readHelper(peer); readHelper(peer)
            writeHelper(peer, "OK".toByteArray())
            assertEquals(64, readHelper(peer).size)
            writeHelper(peer, ByteArray(QUICK_ACK_BYTES))
        }.use { helper ->
            val config = EngineConfig(freePort(), "31".repeat(16),
                HelperSettings("127.0.0.1", helper.port, TlsFixture.pin, "test-".repeat(8)))
            ProxyEngine(config, listenerSocket = { listener }, listener = events::add).use { engine ->
                engine.start()
                Socket("127.0.0.1", config.port).use { client ->
                    client.getOutputStream().write(clientInit(hex(config.secretHex), TransportProtocol.INTERMEDIATE, -2))
                    assertTrue(writes.await(3, TimeUnit.SECONDS))
                    await { engine.snapshot().activeConnections == 0 }
                    assertEquals(0L, engine.snapshot().bytesDown)
                    assertTrue(events.none { it.code == EventCode.UPSTREAM_UNAVAILABLE || it.code == EventCode.TIMEOUT })
                }
            }
            helper.assertSuccess()
        }
    }

    private fun verifyClientCancellation(media: Boolean) {
        val handshake = ClientHandshake(2, media, TransportProtocol.INTERMEDIATE, ByteArray(48))
        val sent = java.util.concurrent.CopyOnWriteArrayList<Int>()
        DirectRoutePlanner({ _, child ->
            object : BinaryTransport {
                override fun send(bytes: ByteArray) { sent += bytes.size }
                override fun receive(): ByteArray? {
                    while (!child.closed) Thread.sleep(5)
                    return null
                }
                override fun close() { child.close() }
            }
        }, useRelays = false).use { planner ->
            val preferred = planner.plan(handshake).last()
            planner.confirm(preferred)
            val config = EngineConfig(freePort(), "27".repeat(16))
            val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { h, io -> planner.connect(h, io) }
            ProxyEngine(config, connector).use { engine ->
                engine.start()
                for (reset in listOf(false, true)) {
                    val previousUpload = engine.snapshot().bytesUp
                    Socket("127.0.0.1", config.port).use { client ->
                        if (reset) client.setSoLinger(true, 0)
                        val secret = hex(config.secretHex)
                        val init = clientInit(secret, handshake.protocol, if (media) -handshake.dc else handshake.dc)
                        val key = java.security.MessageDigest.getInstance("SHA-256").digest(init.copyOfRange(8, 40) + secret)
                        val cipher = StreamCipher(key, init.copyOfRange(40, 56)).also { it.skipInit() }
                        client.getOutputStream().write(init + cipher.update(byteArrayOf(4, 0, 0, 0, 1, 2, 3, 4)))
                        await { engine.snapshot().bytesUp == previousUpload + 8L }
                    }
                    await { engine.snapshot().activeConnections == 0 }
                    assertEquals(preferred, planner.plan(handshake).first())
                }
                assertEquals(listOf(64, 8, 64, 8), sent)
            }
        }
    }

    @Test fun clientDisconnectDuringUpstreamSetupReleasesSlotAndPendingSocket() {
        assertSetupCancelled(ByteArray(0))
        assertSetupCancelled(ByteArray(8))
    }

    @Test fun disconnectAfterTwoFullChunksStillCancelsSetupAndFreesTheOnlySlot() {
        // Even a single write must take at least two reads. The relay never becomes ready.
        assertSetupCancelled(ByteArray(2 * STREAM_CHUNK_BYTES))
    }

    private fun assertSetupCancelled(queued: ByteArray) {
        val dialing = CountDownLatch(1)
        val peerClosed = CountDownLatch(1)
        LocalServer { remote ->
            while (remote.getInputStream().read() >= 0) { }
            peerClosed.countDown()
        }.use { server ->
            val port = freePort()
            val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, io ->
                val pending = io.track(Socket("127.0.0.1", server.port))
                dialing.countDown()
                io.operation("tls", HANDSHAKE_TIMEOUT_MS, pending) { pending.getInputStream().read() }
                throw java.io.EOFException()
            }
            ProxyEngine(EngineConfig(port, "23".repeat(16), maxConnections = 1), connector).use { engine ->
                engine.start()
                Socket("127.0.0.1", port).use { client ->
                    client.getOutputStream().write(clientInit(hex("23".repeat(16)), TransportProtocol.PADDED_INTERMEDIATE, 2) + queued)
                    assertTrue(dialing.await(1, TimeUnit.SECONDS))
                }
                assertTrue("The peer's disconnect must abort its pending upstream dial", peerClosed.await(1, TimeUnit.SECONDS))
                await { engine.snapshot().activeConnections == 0 }
                assertEquals(0L, engine.snapshot().bytesUp)
                Socket("127.0.0.1", port).use { await { engine.snapshot().activeConnections == 1 } }
            }
            server.assertSuccess()
        }
    }
}

package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class EngineLifecycleTest {
    @Test fun transientAcceptFailureDoesNotStrandTheListener() {
        val port = freePort()
        val listener = object : ServerSocket() {
            private var first = true
            override fun accept(): Socket {
                if (first) { first = false; throw java.net.SocketException("transient") }
                return super.accept()
            }
        }
        ProxyEngine(EngineConfig(port, "08".repeat(16)), listenerSocket = { listener }).use { engine ->
            engine.start()
            Socket("127.0.0.1", port).use {
                // TCP can succeed against a dead acceptor's backlog.
                await { engine.snapshot().activeConnections == 1 }
                assertEquals(EngineState.RUNNING, engine.snapshot().state)
            }
        }
    }

    @Test fun persistentAcceptFailureRetiresTheRunAndReleasesItsPort() {
        val port = freePort()
        val config = EngineConfig(port, "08".repeat(16))
        val events = CopyOnWriteArrayList<EngineEvent>()
        val listener = object : ServerSocket() {
            var calls = 0
            override fun accept(): Socket {
                if (++calls == 1) return super.accept()
                throw java.net.SocketException("permanent")
            }
        }
        ProxyEngine(config, listenerSocket = { listener }, listener = events::add).use { engine ->
            engine.start()
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3_000
                assertEquals(-1, client.getInputStream().read())
                await { events.any { it.code == EventCode.STOPPED } }
            }
            assertEquals(EngineState.STOPPED, engine.snapshot().state)
            assertEquals(0, engine.snapshot().activeConnections)
            assertTrue(listener.isClosed)
            assertTrue(listener.calls in 3..6)
            ProxyEngine(config).use { replacement -> replacement.start() }
        }
        assertEquals(1, events.count { it.code == EventCode.STOPPED })
    }

    @Test fun stoppedStateIsPublishedOnlyAfterTheListenerReleasesItsPort() {
        val port = freePort()
        val config = EngineConfig(port, "07".repeat(16))
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val listener = object : ServerSocket() {
            override fun close() {
                closeStarted.countDown()
                try { assertTrue(releaseClose.await(5, TimeUnit.SECONDS)) } finally { super.close() }
            }
        }
        ProxyEngine(config, listenerSocket = { listener }).use { engine ->
            engine.start()
            val stop = FutureTask<Unit> { engine.stop() }
            Thread(stop).apply { isDaemon = true; start() }
            try {
                assertTrue(closeStarted.await(2, TimeUnit.SECONDS))
                assertEquals(EngineState.RUNNING, engine.snapshot().state)
            } finally {
                releaseClose.countDown()
                stop.get(2, TimeUnit.SECONDS)
            }
            assertEquals(EngineState.STOPPED, engine.snapshot().state)
            ProxyEngine(config).use { replacement -> replacement.start() }
        }
    }

    @Test fun activeListenerCannotBeDuplicatedAndStoppedAcceptedConnectionAllowsPortReuse() {
        val port = freePort()
        val config = EngineConfig(port, "06".repeat(16))
        ProxyEngine(config).use { first ->
            first.start()
            ProxyEngine(config).use { duplicate ->
                try { duplicate.start(); fail() } catch (error: EngineException) {
                    assertEquals(EngineFailureCode.PORT_UNAVAILABLE, error.code)
                }
            }
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                await { first.snapshot().activeConnections == 1 }
                first.stop()
                assertEquals(-1, client.getInputStream().read())
                java.net.ServerSocket().use { rebound ->
                    rebound.reuseAddress = true
                    rebound.bind(java.net.InetSocketAddress("127.0.0.1", port))
                    assertTrue(rebound.isBound)
                }
                first.start()
                assertEquals(EngineState.RUNNING, first.snapshot().state)
            }
        }
    }

    @Test fun stopClosesPendingHandshakeAndAllowsRestart() {
        val port = freePort()
        val events = CopyOnWriteArrayList<EngineEvent>()
        val engine = ProxyEngine(EngineConfig(port, "01".repeat(16)), events::add)
        try {
            repeat(3) {
                engine.start()
                val client = Socket("127.0.0.1", port).apply { soTimeout = 2_000 }
                await { engine.snapshot().activeConnections == 1 }
                assertEquals(EngineState.RUNNING, engine.snapshot().state)
                engine.stop()
                assertEquals(-1, client.getInputStream().read())
                client.close()
                assertEquals(EngineState.STOPPED, engine.snapshot().state)
                assertEquals(0, engine.snapshot().activeConnections)
            }
            assertEquals(3, events.count { it.code == EventCode.STARTED })
        } finally { engine.stop() }
    }

    @Test fun connectionLimitAndMalformedInitAreHandledLocally() {
        val events = CopyOnWriteArrayList<EngineEvent>()
        val port = freePort()
        ProxyEngine(EngineConfig(port, "02".repeat(16), maxConnections = 1), events::add).use { engine ->
            engine.start()
            Socket("127.0.0.1", port).use { first ->
                await { engine.snapshot().activeConnections == 1 }
                Socket("127.0.0.1", port).use { second ->
                    second.soTimeout = 2_000
                    assertEquals(-1, second.getInputStream().read())
                }
                first.getOutputStream().write(ByteArray(64))
                await { engine.snapshot().activeConnections == 0 }
                assertTrue(events.any { it.code == EventCode.CONNECTION_LIMIT })
                assertTrue(events.any { it.code == EventCode.INVALID_HANDSHAKE })
            }
        }
    }

    @Test fun unsupportedDcNeverOpensUpstream() {
        val events = CopyOnWriteArrayList<EngineEvent>()
        val port = freePort()
        val secret = "03".repeat(16)
        ProxyEngine(EngineConfig(port, secret), events::add).use { engine ->
            engine.start()
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                client.getOutputStream().write(clientInit(hex(secret), TransportProtocol.INTERMEDIATE, 10002))
                assertEquals(-1, client.getInputStream().read())
                await { events.any { it.code == EventCode.UNSUPPORTED_DC } }
                assertFalse(events.any { it.code == EventCode.ROUTE_CONNECTED })
            }
        }
    }

    @Test fun invalidConfigurationHasOnlySafePublicError() {
        val credential = "PRIVATE_TEST_CREDENTIAL"
        val config = EngineConfig(secretHex = credential)
        assertFalse(config.toString().contains(credential))
        try { ProxyEngine(config).start(); fail() } catch (error: EngineException) {
            assertEquals(EngineFailureCode.INVALID_CONFIGURATION, error.code)
            assertEquals("INVALID_CONFIGURATION", error.message)
            assertNull(error.cause)
        }
        assertFalse(HelperSettings("local", fingerprintHex = credential, token = credential).toString().contains(credential))
    }

    @Test fun watchdogClosesBlockingOperationAndEveryTrackedSocket() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket("127.0.0.1", server.localPort).use { peer ->
                val io = SessionIo()
                io.track(server.accept())
                val completed = java.util.concurrent.CountDownLatch(1)
                val worker = Thread {
                    try { io.operation("blocked", 1) { io.track(Socket()).close(); Thread.sleep(10_000) } }
                    catch (_: Exception) {} finally { completed.countDown() }
                }
                worker.isDaemon = true; worker.start()
                await { worker.state == Thread.State.TIMED_WAITING }
                io.expire(Long.MAX_VALUE)
                assertTrue(io.timedOut)
                peer.soTimeout = 1_000
                assertEquals(-1, peer.getInputStream().read())
                worker.interrupt()
                assertTrue(completed.await(1, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(io.closed)
            }
        }
    }

    @Test fun watchdogSleepsWithNoConnectionsAndResumesOnAdmission() {
        val port = freePort()
        ProxyEngine(EngineConfig(port, "08".repeat(16))).use { engine ->
            engine.start()
            val run = engine.javaClass.getDeclaredField("run").apply { isAccessible = true }.get(engine)
            val watchdog = run.javaClass.getDeclaredField("watchdog").apply { isAccessible = true }
                .get(run) as ScheduledThreadPoolExecutor
            assertEquals(0, watchdog.poolSize)

            Socket("127.0.0.1", port).use {
                await { watchdog.completedTaskCount > 0 }
                Socket("127.0.0.1", port).use {
                    await { engine.snapshot().activeConnections == 2 }
                }
                await { engine.snapshot().activeConnections == 1 }
                val count = watchdog.completedTaskCount
                await { watchdog.completedTaskCount > count }
            }
            await { engine.snapshot().activeConnections == 0 && watchdog.queue.isEmpty() && watchdog.activeCount == 0 }
            val idleCount = watchdog.completedTaskCount
            Thread.sleep(250)
            assertEquals(idleCount, watchdog.completedTaskCount)

            Socket("127.0.0.1", port).use { client ->
                await { watchdog.completedTaskCount > idleCount }
                engine.networkChanged()
                client.soTimeout = 2_000
                assertEquals(-1, client.getInputStream().read())
            }
            await { engine.snapshot().activeConnections == 0 && watchdog.queue.isEmpty() }
        }
    }

    @Test fun onlyQuietEstablishedSocketsBackOffAndChildDeadlinesWakeTheWatchdog() {
        verifyWatchdog(false)
        verifyWatchdog(true)
    }

    private fun verifyWatchdog(proactive: Boolean) {
        val port = freePort()
        val secret = "09".repeat(16)
        val connected = java.util.concurrent.CompletableFuture<SessionIo>()
        val release = CountDownLatch(1)
        val connector: (ClientHandshake, SessionIo) -> BinaryTransport = { _, io ->
            object : BinaryTransport {
                override fun send(bytes: ByteArray) { connected.complete(io) }
                override val proactivePing = proactive
                override fun keepAliveDelayNanos(nowNanos: Long) =
                    if (proactive) TimeUnit.SECONDS.toNanos(30) else Long.MAX_VALUE
                override fun receive(): ByteArray? { release.await(); return null }
                override fun close() { io.close() }
            }
        }
        ProxyEngine(EngineConfig(port, secret), connector).use { engine ->
            engine.start()
            val run = engine.javaClass.getDeclaredField("run").apply { isAccessible = true }.get(engine)
            val period = run.javaClass.getDeclaredField("watchdogPeriodMs").apply { isAccessible = true }
            fun interval() = synchronized(run) { period.getLong(run) }
            try {
                Socket("127.0.0.1", port).use { quiet ->
                    quiet.getOutputStream().write(clientInit(hex(secret), TransportProtocol.INTERMEDIATE, 2))
                    val io = connected.get(2, TimeUnit.SECONDS)
                    await { interval() == IDLE_WATCHDOG_MS }
                    assertEquals(5_000L, interval())
                    io.child().use { child ->
                        child.operation("connect", 100) {
                            assertEquals("A short operation must wake the timer before blocking", 100L, interval())
                        }
                        await { interval() == IDLE_WATCHDOG_MS }
                        child.expectFirstReply()
                        await { interval() == 100L }
                        child.receivedFirstReply()
                        await { interval() == IDLE_WATCHDOG_MS }
                    }
                    Socket("127.0.0.1", port).use {
                        await { engine.snapshot().activeConnections == 2 }
                        assertEquals(100L, interval())
                    }
                    await { interval() == IDLE_WATCHDOG_MS }
                    assertEquals(1, engine.snapshot().activeConnections)
                    assertEquals(0L, engine.snapshot().bytesUp)
                    assertFalse(io.closed)
                }
            } finally { release.countDown() }
            await { interval() == 0L }
        }
    }
}

internal fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
internal fun await(predicate: () -> Boolean) {
    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
    while (!predicate()) { if (System.nanoTime() > deadline) throw AssertionError("Condition timed out"); Thread.sleep(10) }
}

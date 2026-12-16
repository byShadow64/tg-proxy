package io.github.byshadow64.tgproxy.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class IdleAndRoutingTest {
    @Test fun setupCannotSucceedBetweenItsDeadlineAndTheNextWatchdogTick() {
        val now = AtomicLong()
        SessionIo(nanoTime = now::get).use { io ->
            val late = io.track(Socket())
            assertThrows(java.net.SocketTimeoutException::class.java) {
                io.operation("tls", 30, late) { now.addAndGet(TimeUnit.MILLISECONDS.toNanos(30)) }
            }
            assertTrue(late.isClosed)
            assertEquals(EngineStage.TLS, io.failureStage)
            assertFalse(io.closed)
            assertFalse(io.timedOut)
            assertTrue(deadlines(io).isEmpty())
            io.clearSetupFailure()
            val next = io.track(Socket())
            io.operation("tls", 30, next) { now.addAndGet(TimeUnit.MILLISECONDS.toNanos(29)) }
            assertFalse(next.isClosed)
            assertNull(io.failureStage)
        }
    }

    @Test fun websocketCanIdleWithoutDeadlineButPartialFrameStillTimesOut() {
        for (partial in listOf(false, true)) {
            val ready = CountDownLatch(1); val release = CountDownLatch(1)
            LocalServer { socket ->
                serveUpgrade(socket)
                if (partial) socket.getOutputStream().apply { write(0x82); flush() }
                ready.countDown(); release.await()
                if (!partial) socket.getOutputStream().apply { write(wsFrame(2, byteArrayOf(42))); flush() }
            }.use { server ->
                SessionIo().use { io ->
                    WebSocketTransport.upgrade(io.track(Socket("127.0.0.1", server.port)), "localhost", io).use { transport ->
                        val result = AtomicReference<ByteArray?>(); val done = CountDownLatch(1)
                        val reader = Thread { try { result.set(transport.receive()) } catch (_: Exception) {} finally { done.countDown() } }.apply { isDaemon = true; start() }
                        assertTrue(ready.await(1, TimeUnit.SECONDS))
                        if (partial) await { deadlines(io).contains("ws-frame") }
                        io.expire(Long.MAX_VALUE)
                        assertEquals(partial, io.closed)
                        if (partial) { assertTrue(io.timedOut); assertEquals(EngineStage.FRAME_PROGRESS, io.failureStage) }
                        release.countDown(); assertTrue(done.await(2, TimeUnit.SECONDS))
                        if (!partial) assertArrayEquals(byteArrayOf(42), result.get())
                        reader.join(100)
                    }
                }
                server.assertSuccess()
            }
        }
    }

    @Test fun controlFramesAndEmptyContinuationsCannotKeepAnIncompleteMessageAlive() {
        for (start in listOf(byteArrayOf(42), ByteArray(0))) {
            val now = AtomicLong(System.nanoTime())
            val pong = CountDownLatch(1)
            LocalServer { socket ->
                serveUpgrade(socket)
                val output = socket.getOutputStream()
                output.write(wsFrame(2, start, fin = false))
                output.write(wsFrame(9, byteArrayOf(1)))
                output.flush()
                assertEquals(10, readClientWs(socket).first)
                now.addAndGet(TimeUnit.SECONDS.toNanos(90))
                output.write(wsFrame(10, ByteArray(0)))
                output.write(wsFrame(0, ByteArray(0), fin = false))
                output.write(wsFrame(9, byteArrayOf(2)))
                output.flush()
                assertEquals(10, readClientWs(socket).first)
                pong.countDown()
                assertEquals(-1, socket.getInputStream().read())
            }.use { server ->
                SessionIo().use { io ->
                    val socket = io.track(Socket("127.0.0.1", server.port))
                    WebSocketTransport.upgrade(socket, "kws2.web.telegram.org", io, keepAliveClock = now::get).use { transport ->
                        if (start.isNotEmpty()) assertArrayEquals(start, transport.receive())
                        val read = FutureTask { runCatching { transport.receive() } }
                        Thread(read).apply { isDaemon = true; start() }
                        assertTrue(pong.await(2, TimeUnit.SECONDS))
                        await { "ws-frame" !in deadlines(io) && "ws-write" !in deadlines(io) }
                        io.expire(now.get() + TimeUnit.SECONDS.toNanos(29))
                        assertFalse(io.closed)
                        io.expire(now.get() + TimeUnit.SECONDS.toNanos(30))
                        assertTrue("Missing continuation must time out after 120 seconds", io.timedOut)
                        assertEquals(EngineStage.FRAME_PROGRESS, io.failureStage)
                        assertTrue(socket.isClosed)
                        read.get(1, TimeUnit.SECONDS)
                    }
                }
                server.assertSuccess()
            }
        }
    }

    @Test fun slowPayloadRenewsContinuationDeadlineAndFinalFrameReturnsToUnlimitedIdle() {
        val now = AtomicLong(System.nanoTime())
        LocalServer { socket ->
            serveUpgrade(socket)
            socket.getOutputStream().apply {
                write(wsFrame(2, byteArrayOf(1), fin = false))
                write(wsFrame(0, byteArrayOf(2), fin = false))
                write(wsFrame(0, byteArrayOf(3)))
                write(wsFrame(2, byteArrayOf(4)))
                flush()
            }
        }.use { server ->
            SessionIo().use { io ->
                val socket = io.track(Socket("127.0.0.1", server.port))
                WebSocketTransport.upgrade(socket, "kws2.web.telegram.org", io, keepAliveClock = now::get).use { transport ->
                    for (value in 1..4) {
                        assertArrayEquals(byteArrayOf(value.toByte()), transport.receive())
                        io.expire(now.addAndGet(TimeUnit.SECONDS.toNanos(if (value < 3) 100 else 300)))
                        assertFalse(io.closed)
                    }
                }
            }
            server.assertSuccess()
        }
    }

    @Test fun helperCanIdleWithoutDeadlineButPartialLengthStillTimesOut() {
        for (partial in listOf(false, true)) {
            val ready = CountDownLatch(1); val release = CountDownLatch(1)
            TlsFixture.server { socket ->
                readHelper(socket); readHelper(socket); writeHelper(socket, "OK".toByteArray())
                if (partial) socket.getOutputStream().apply { write(0); flush() }
                ready.countDown(); release.await()
                if (!partial) writeHelper(socket, byteArrayOf(43))
            }.use { server ->
                SessionIo().use { io ->
                    HelperTransport.connect(HelperSettings("127.0.0.1", server.port, TlsFixture.pin, "local-fixture-token".repeat(3)), "kws2.web.telegram.org", io).use { transport ->
                        val result = AtomicReference<ByteArray?>(); val done = CountDownLatch(1)
                        Thread { try { result.set(transport.receive()) } catch (_: Exception) {} finally { done.countDown() } }.apply { isDaemon = true; start() }
                        assertTrue(ready.await(1, TimeUnit.SECONDS))
                        if (partial) await { deadlines(io).contains("helper-frame") }
                        io.expire(Long.MAX_VALUE); assertEquals(partial, io.closed)
                        release.countDown(); assertTrue(done.await(2, TimeUnit.SECONDS))
                        if (!partial) assertArrayEquals(byteArrayOf(43), result.get())
                    }
                }
                server.assertSuccess()
            }
        }
    }

    @Test fun setupTimeoutAbortsOnlyAttemptAndLeavesSessionAvailableForNextRoute() {
        LocalServer { socket -> while (socket.getInputStream().read() >= 0) {} }.use { server ->
            SessionIo().use { io ->
                val socket = io.track(Socket("127.0.0.1", server.port))
                val done = CountDownLatch(1)
                Thread {
                    try { io.operation("tls", 1, socket) { socket.getInputStream().read() } }
                    catch (failure: Exception) { assertTrue(failure is java.net.SocketTimeoutException) }
                    finally { done.countDown() }
                }.apply { isDaemon = true; start() }
                await { deadlines(io).contains("tls") }
                io.expire(Long.MAX_VALUE)
                assertTrue(done.await(1, TimeUnit.SECONDS)); assertFalse(io.closed); assertFalse(io.timedOut); assertTrue(socket.isClosed)
                assertEquals(EngineStage.TLS, io.failureStage)
            }
            server.assertSuccess()
        }
    }

    @Test fun firstReplyDeadlineRequiresTrafficAndIsCanceledByResponse() {
        SessionIo().use { idle -> idle.expire(Long.MAX_VALUE); assertFalse(idle.closed) }
        SessionIo().use { pending -> pending.expectFirstReply(); pending.expire(Long.MAX_VALUE); assertTrue(pending.timedOut); assertEquals(EngineStage.FIRST_REPLY, pending.failureStage) }
        SessionIo().use { replied -> replied.expectFirstReply(); replied.receivedFirstReply(); replied.expire(Long.MAX_VALUE); assertFalse(replied.closed) }
    }

    @Test fun routeCacheRequiresResponseIsPerDcAndMediaAndInvalidatesOnFailure() {
        val attempts = mutableListOf<DirectRoute>()
        val fake = object : BinaryTransport { override fun send(bytes: ByteArray) {}; override fun receive(): ByteArray? = null; override fun close() {} }
        val planner = DirectRoutePlanner({ route, _ -> attempts += route; fake })
        val normal = ClientHandshake(2, false, TransportProtocol.INTERMEDIATE, ByteArray(48))
        val media = normal.copy(media = true)
        val mediaRoute = planner.plan(media).first { it.strategy == DirectStrategy.FIXED_IP }
        assertEquals(DirectStrategy.OFFICIAL_DNS, planner.plan(media).first().strategy)
        assertEquals(DirectStrategy.FIXED_IP, planner.plan(normal).first().strategy)
        planner.confirm(mediaRoute)
        assertEquals(mediaRoute, planner.plan(media).first()); assertEquals(DirectStrategy.FIXED_IP, planner.plan(normal).first().strategy)
        planner.fail(mediaRoute)
        assertFalse(planner.plan(media).contains(mediaRoute))
        SessionIo().use { io -> planner.connect(media, io).use { connected ->
            assertEquals(attempts.single(), connected.route)
            // Merely connecting did not install a cache entry; only this explicit response confirmation does.
            connected.confirmedResponse(); assertEquals(connected.route, planner.plan(media).first())
        } }
    }

    @Test fun frontingIdentityCannotAcceptCamouflageOrArbitraryCaIssuedCertificate() {
        assertTrue(matchesTelegramName("telegram.org", "telegram.org"))
        assertTrue(matchesTelegramName("*.web.telegram.org", "kws2.web.telegram.org"))
        assertFalse(matchesTelegramName("*.telegram.org", "kws2.web.telegram.org"))
        assertFalse(matchesTelegramName("*.org", "telegram.org"))
        assertFalse(matchesTelegramName("sprinthost.ru", "kws2.web.telegram.org"))
        // The fixture identifies localhost only; even a separately trusted chain cannot identify Telegram.
        val certificate = TlsFixture::class.java.getDeclaredField("certificate").apply { isAccessible = true }.get(TlsFixture) as java.security.cert.X509Certificate
        try { verifyTelegramIdentity(certificate, "kws2.web.telegram.org"); fail() } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {}
        try { verifyTelegramIdentity(certificate, "attacker.example"); fail() } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {}
    }
}

internal fun deadlines(io: SessionIo): Set<*> = (SessionIo::class.java.getDeclaredField("deadlines").apply { isAccessible = true }.get(io) as Map<*, *>).keys

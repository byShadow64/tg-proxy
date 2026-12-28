package io.github.byshadow64.tgproxy.core

import io.github.byshadow64.tgproxy.core.AutomaticRoutePlanner.Path
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

class AutomaticRoutePlannerTest {
    private var time = 0L
    private var network = NetworkClass.WIFI
    private val planner = AutomaticRoutePlanner(true, { network }, { time })
    private val chat = ClientHandshake(2, false, TransportProtocol.INTERMEDIATE, ByteArray(48))
    private val media = chat.copy(media = true)
    private fun advance(ms: Long) { time += TimeUnit.MILLISECONDS.toNanos(ms) }

    private class Idle : BinaryTransport {
        var closed = false
        override fun close() { closed = true }
        override fun send(bytes: ByteArray) = error("No speculative client bytes")
        override fun receive() = error("No speculative probes")
    }

    private fun sample(target: ClientHandshake, latency: Long, burstMs: Long? = null): Path {
        SessionIo().use { io ->
            val flow = planner.connect(target, io) { _, _, _ -> Idle() }
            flow.sentFirstPacket()
            advance(latency)
            flow.delivered(32, 0, time)
            if (burstMs != null) {
                repeat(4) {
                    val start = time
                    advance(burstMs)
                    flow.delivered(64 * 1024, start, time)
                }
            }
            return flow.path
        }
    }

    @Test fun chatLatencyAndMediaThroughputAreIndependentAcrossDataCenters() {
        assertEquals(Path.DIRECT, sample(chat, 40))
        assertEquals(Path.PRIMARY, sample(chat, 100))
        assertEquals(Path.DIRECT, sample(chat, 35))
        assertEquals(Path.DIRECT, sample(media, 45, 80))
        assertEquals(Path.PRIMARY, sample(media, 120, 10))
        assertEquals(Path.PRIMARY, sample(media, 105))
        assertEquals(Path.DIRECT, sample(chat, 35))
        assertEquals(Path.DIRECT, sample(media.copy(dc = 4), 25))
    }

    @Test fun comparableLatencyKeepsWinnerAndIdleTimeIsNotMeasuredAsMediaTransfer() {
        assertEquals(Path.DIRECT, sample(media, 100, 1_900))
        assertEquals(Path.PRIMARY, sample(media, 92, 40))
        repeat(5) { assertEquals(Path.DIRECT, sample(media, 100)) }
        advance(120_000)
        assertEquals(Path.PRIMARY, sample(media, 10))
        assertEquals(Path.PRIMARY, sample(media, 10))
    }

    @Test fun delayedFirstReplyFailureCannotSuppressNewerSuccessAtSameClockTick() {
        sample(chat, 10)
        sample(chat, 100)
        SessionIo().use { io ->
            val slow = planner.connect(chat, io) { _, _, _ -> Idle() }
            assertEquals(Path.DIRECT, slow.path)
            slow.sentFirstPacket()
            assertEquals(Path.DIRECT, sample(chat, 0))
            slow.failedFirstReply()
            assertEquals(Path.DIRECT, sample(chat, 10))
        }
    }

    @Test fun delayedSetupFailureDoesNotRemoveConfirmedPreferredPath() {
        sample(chat, 10)
        sample(chat, 100)
        SessionIo().use { io ->
            val fallback = planner.connect(chat, io) { path, _, _ ->
                if (path == Path.DIRECT) {
                    assertEquals(Path.DIRECT, sample(chat, 15))
                    throw ConnectException()
                }
                Idle()
            }
            assertEquals(Path.PRIMARY, fallback.path)
            assertEquals(Path.DIRECT, sample(chat, 10))
        }
    }

    @Test fun simultaneousColdMediaDialsAreBalancedWithoutDuplicatingPayload() {
        SessionIo().use { io ->
            val opened = List(8) { planner.connect(media, io) { _, _, _ -> Idle() } }
            assertEquals(List(4) { listOf(Path.DIRECT, Path.PRIMARY) }.flatten(), opened.map { it.path })
            assertTrue(opened.none { (it.transport as Idle).closed })
        }
    }

    private fun AutomaticRoutePlanner.Flow.chunk(ms: Long) {
        val start = time
        advance(ms)
        delivered(64 * 1024, start, time)
    }

    private fun mediaFlow(io: SessionIo, latency: Long, chunkMs: Long): AutomaticRoutePlanner.Flow =
        planner.connect(media, io) { _, _, _ -> Idle() }.also { flow ->
            flow.sentFirstPacket()
            advance(latency)
            flow.delivered(32, 0, time)
            repeat(2) { flow.chunk(chunkMs) }
        }

    @Test fun aSmallMediaBurstCanFavorFasterTransferOverLowerLatency() {
        SessionIo().use { io ->
            assertEquals(Path.DIRECT, mediaFlow(io, 20, 100).path)
            assertEquals(Path.PRIMARY, mediaFlow(io, 80, 5).path)
            assertEquals(Path.PRIMARY, sample(media, 80))
        }
    }

    @Test fun twoMidTransferStallsMoveOnlyNewSessionsAndRecoveryUsesOneTrial() {
        SessionIo().use { io ->
            val slow = mediaFlow(io, 10, 5)
            assertEquals(Path.PRIMARY, mediaFlow(io, 100, 25).path)
            slow.chunk(2_000)
            // A seek or an isolated pause must not dislodge the winner.
            assertEquals(Path.DIRECT, planner.connect(media, io) { _, _, _ -> Idle() }.path)
            repeat(2) { slow.chunk(5) }
            slow.chunk(2_000)
            assertEquals(Path.PRIMARY, sample(media, 100))
            assertFalse((slow.transport as Idle).closed)
            advance(30_001)
            val trial = planner.connect(media, io) { _, _, _ -> Idle() }
            assertEquals(Path.DIRECT, trial.path)
            repeat(3) { assertEquals(Path.PRIMARY, sample(media, 100)) }
            trial.sentFirstPacket()
            advance(5)
            trial.delivered(32, 0, time)
            assertEquals(Path.DIRECT, sample(media, 5))
        }
    }

    @Test fun idleAndClientBackpressureDoNotCountAsUpstreamStalls() {
        SessionIo().use { io ->
            val flow = mediaFlow(io, 10, 5)
            mediaFlow(io, 100, 25)
            repeat(2) {
                advance(2_000) // Local write was blocked between reads.
                flow.chunk(2_000)
                repeat(2) { flow.chunk(5) }
                flow.chunk(11_000) // A break between requests.
                repeat(2) { flow.chunk(5) }
            }
            assertEquals(Path.DIRECT, sample(media, 10))
        }
    }

    @Test fun resetsDuringTwoTransfersPreferAnotherPathButKeepTheFirstAsFallback() {
        SessionIo().use { io ->
            mediaFlow(io, 10, 5).upstreamInterrupted(false)
            mediaFlow(io, 100, 25)
            val second = mediaFlow(io, 10, 5)
            assertEquals(Path.DIRECT, second.path)
            second.upstreamInterrupted(false)
            val attempts = mutableListOf<Path>()
            val recovered = planner.connect(media, io) { path, _, _ ->
                attempts += path
                if (path == Path.PRIMARY) throw ConnectException()
                Idle()
            }
            assertEquals(listOf(Path.PRIMARY, Path.DIRECT), attempts)
            assertEquals(Path.DIRECT, recovered.path)
        }
    }

    @Test fun busyPrimaryFallsBackAndReturnsGraduallyAfterCooldown() {
        SessionIo().use { io ->
            val chosen = planner.connect(media, io) { path, _, _ ->
                when (path) {
                    Path.DIRECT -> throw ConnectException()
                    Path.PRIMARY -> throw HelperRejectedException(EventCode.HELPER_BUSY)
                    Path.BACKUP -> Idle()
                }
            }
            assertEquals(Path.BACKUP, chosen.path)
            chosen.sentFirstPacket()
            chosen.delivered(10, time, time)
            advance(30_001)
            val trials = List(2) { planner.connect(media, io) { _, _, _ -> Idle() } }
            assertEquals(setOf(Path.PRIMARY, Path.DIRECT), trials.map { it.path }.toSet())
            repeat(4) { assertEquals(Path.BACKUP, sample(media, 15)) }
            trials.single { it.path == Path.PRIMARY }.apply {
                sentFirstPacket()
                advance(50)
                delivered(10, time, time)
            }
            assertEquals(Path.PRIMARY, sample(media, 45))
            assertFalse((chosen.transport as Idle).closed)
        }
    }

    @Test fun onlyRecentHintsCrossNetworkChangesAndStaleSessionsCannotOverwriteThem() {
        sample(chat, 220)
        sample(chat, 30)
        val old = planner.connect(chat, SessionIo()) { _, _, _ -> Idle() }
        assertEquals(Path.PRIMARY, old.path)
        network = NetworkClass.CELLULAR
        planner.networkChanged()
        old.failedFirstReply()
        assertEquals(Path.DIRECT, sample(chat, 10))
        network = NetworkClass.WIFI
        planner.networkChanged()
        assertEquals(Path.PRIMARY, sample(chat, 40))
        advance(610_000)
        planner.networkChanged()
        assertEquals(Path.DIRECT, sample(chat, 100))
        network = NetworkClass.UNKNOWN
        planner.networkChanged()
        sample(chat, 300)
        sample(chat, 10)
        planner.networkChanged()
        assertEquals(Path.DIRECT, sample(chat, 50))
    }

    @Test fun failedSetupsRetireEachSocketBeforeBackupAndAllDialsShareBudget() {
        val attempts = mutableListOf<Path>()
        val children = mutableListOf<SessionIo>()
        SessionIo().use { io ->
            val winner = planner.connect(chat, io) { path, child, budget ->
                assertTrue(children.all { it.closed })
                assertTrue(time / 1_000_000 + budget <= 8_000)
                attempts += path
                children += child
                if (path == Path.BACKUP) Idle() else {
                    advance(budget.toLong())
                    throw SocketTimeoutException()
                }
            }
            assertEquals(Path.BACKUP, winner.path)
            assertFalse(io.closed)
            assertFalse(children.last().closed)
            assertEquals(listOf(Path.DIRECT, Path.PRIMARY, Path.BACKUP), attempts)
        }
        assertTrue(children.all { it.closed })
        assertEquals(Path.BACKUP, sample(chat, 5))
        advance(31_000)
        assertNotEquals(Path.BACKUP, sample(chat, 25))
    }

    @Test fun resolverFailureDuringDirectSetupFallsBackToHelperOnce() {
        val dials = mutableListOf<Path>()
        SharedHostResolver({ throw UnknownHostException() }).use { resolver ->
            DirectRoutePlanner({ route, child ->
                resolver.resolveAll(route.host, child)
                error("Unexpected DNS success")
            }, useRelays = false).use { direct ->
                SessionIo().use { io ->
                    val flow = planner.connect(chat, io) { path, attempt, budget ->
                        dials += path
                        if (path == Path.DIRECT) direct.connect(chat, attempt, budget.toLong()) else Idle()
                    }
                    assertEquals(Path.PRIMARY, flow.path)
                    assertEquals(listOf(Path.DIRECT, Path.PRIMARY), dials)
                    assertFalse(io.closed)
                }
            }
        }
    }

    @Test fun replacingTheNetworkAbortsPendingFallback() {
        val dials = mutableListOf<Path>()
        SessionIo().use { io ->
            assertThrows(EOFException::class.java) {
                planner.connect(chat, io) { path, _, _ ->
                    dials += path
                    planner.networkChanged()
                    throw ConnectException()
                }
            }
            assertEquals(listOf(Path.DIRECT), dials)
        }
    }

    @Test fun saturatedDirectQueueCanUseHelperWithoutCoolingDownDirect() {
        val dials = mutableListOf<Path>()
        DirectRoutePlanner({ _, child ->
            child.operation("dns", 500) { throw RejectedExecutionException() }
        }, useRelays = false).use { direct ->
            SessionIo().use { io ->
                val flow = planner.connect(chat, io) { path, attempt, budget ->
                    dials += path
                    if (path == Path.DIRECT) direct.connect(chat, attempt, budget.toLong()) else Idle()
                }
                assertEquals(Path.PRIMARY, flow.path)
                assertEquals(listOf(Path.DIRECT, Path.PRIMARY), dials)
                assertFalse(io.closed)
            }
        }
        assertEquals(Path.DIRECT, sample(chat, 40))
    }

    @Test fun repeatedSoftRefreshKeepsTheOriginalDeadlineAndDoesNotReplayDials() {
        val dials = mutableListOf<Path>()
        SessionIo().use { io ->
            val chosen = planner.connect(chat, io) { path, _, budget ->
                dials += path
                assertTrue(time / 1_000_000 + budget <= 8_000)
                if (path == Path.BACKUP) Idle() else {
                    advance(budget.toLong())
                    planner.networkChanged(replaced = false)
                    throw SocketTimeoutException()
                }
            }
            assertEquals(Path.BACKUP, chosen.path)
            assertEquals(listOf(Path.DIRECT, Path.PRIMARY, Path.BACKUP), dials)
        }
    }

    @Test fun replacingTheNetworkRetiresALateSuccessBeforePublishingIt() {
        val late = Idle()
        SessionIo().use { io ->
            assertThrows(EOFException::class.java) {
                planner.connect(chat, io) { _, _, _ ->
                    planner.networkChanged()
                    late
                }
            }
            assertTrue(late.closed)
        }
    }

    @Test fun lostFirstReplyOnlyChangesTheNextConnectionAndNeverReplaysTheRequest() {
        val dials = mutableListOf<Path>()
        val sent = mutableListOf<ByteArray>()
        val upstream = object : BinaryTransport {
            override fun send(bytes: ByteArray) { sent += bytes }
            override fun receive(): ByteArray? = null
            override fun close() {}
        }
        SessionIo().use { io ->
            val first = planner.connect(chat, io) { path, _, _ -> dials += path; upstream }
            first.transport.send(byteArrayOf(1, 2, 3))
            first.sentFirstPacket()
            assertNull(first.transport.receive())
            first.failedFirstReply()
            assertEquals(listOf(Path.DIRECT), dials)
        }
        SessionIo().use { io ->
            val second = planner.connect(chat, io) { path, _, _ -> dials += path; upstream }
            assertEquals(Path.PRIMARY, second.path)
            assertEquals(listOf(Path.DIRECT, Path.PRIMARY), dials)
            assertArrayEquals(byteArrayOf(1, 2, 3), sent.single())
        }
    }

    @Test fun mobileHelperResetDuringTlsCanFallBackBeforeAnyPayloadIsSent() {
        network = NetworkClass.CELLULAR
        assertEquals(Path.DIRECT, sample(chat, 30))
        val dials = mutableListOf<Path>()
        SessionIo().use { io ->
            val flow = planner.connect(chat, io) { path, attempt, budget ->
                dials += path
                if (path == Path.PRIMARY) attempt.operation("tls", budget) {
                    throw java.net.SocketException("reset")
                }
                Idle()
            }
            assertEquals(listOf(Path.PRIMARY, Path.DIRECT), dials)
            assertEquals(Path.DIRECT, flow.path)
            assertNull(io.failureStage)
            assertFalse(io.closed)
        }
    }

    @Test fun noRetryAfterSecurityRejectionOrCancellationEvenIfBackupAvailable() {
        for (error in listOf(
            PinMismatchException(), ProtocolException(), SSLHandshakeException("fixture"),
            HelperRejectedException(EventCode.HELPER_INVALID_SETTINGS),
            HelperRejectedException(EventCode.HELPER_REJECTED),
            HelperRejectedException(EventCode.HELPER_ROUTE_REJECTED),
            RegistryException(RegistryFailureCode.DEVICE_DENIED),
            RegistryException(RegistryFailureCode.UNVERIFIED_REGISTRY),
            RegistryException(RegistryFailureCode.CANCELLED),
            RegistryException(RegistryFailureCode.RATE_LIMITED),
            RejectedExecutionException(),
            java.util.concurrent.CancellationException(),
        )) {
            val routes = AutomaticRoutePlanner(true, { NetworkClass.UNKNOWN })
            val dials = mutableListOf<Path>()
            SessionIo().use { io ->
                assertSame(error, assertThrows(Exception::class.java) {
                    routes.connect(chat, io) { path, _, _ ->
                        dials += path
                        if (path == Path.DIRECT) throw ConnectException()
                        throw error
                    }
                })
                assertEquals(listOf(Path.DIRECT, Path.PRIMARY), dials)
            }
        }
        val parent = SessionIo()
        var calls = 0
        assertThrows(ConnectException::class.java) {
            planner.connect(chat, parent) { _, _, _ -> calls++; parent.close(); throw ConnectException() }
        }
        assertEquals(1, calls)
        assertThrows(ProtocolException::class.java) {
            planner.connect(chat.copy(dc = 6), SessionIo()) { _, _, _ -> error("Invalid DC reached network") }
        }
    }

    @Test fun lateSetupResultCannotBePublishedAndColdPathsCannotSpin() {
        val late = Idle()
        SessionIo().use { io ->
            assertThrows(SocketTimeoutException::class.java) {
                planner.connect(chat, io) { _, _, _ -> advance(8_001); late }
            }
            assertTrue(late.closed)
            assertThrows(ConnectException::class.java) {
                planner.connect(chat, io) { _, _, _ -> throw ConnectException() }
            }
            assertThrows(ConnectException::class.java) {
                planner.connect(chat, io) { _, _, _ -> error("All routes cooling down") }
            }
        }
    }

    @Test fun allFailedPathsAllowOneDemandDrivenRecoveryWithoutAStampede() {
        for (backup in listOf(false, true)) {
            val routes = AutomaticRoutePlanner(backup, { network }, { time })
            var attempts = 0
            SessionIo().use { io ->
                assertThrows(ConnectException::class.java) {
                    routes.connect(chat, io) { _, _, _ -> attempts++; throw ConnectException() }
                }
            }
            assertEquals(if (backup) 3 else 2, attempts)
            advance(1000)
            fun blocked() = SessionIo().use { io ->
                assertThrows(ConnectException::class.java) {
                    routes.connect(chat, io) { _, _, _ -> error("Duplicate trial") }
                }
            }
            blocked()
            advance(1500)
            SessionIo().use { io ->
                val trial = routes.connect(chat, io) { path, _, budget ->
                    assertEquals(Path.DIRECT, path)
                    assertEquals(8000, budget)
                    repeat(19) { blocked() }
                    Idle()
                }
                blocked()
                trial.sentFirstPacket()
                advance(20)
                trial.delivered(32, time - 20_000_000L, time)
            }
            SessionIo().use { io ->
                assertEquals(Path.DIRECT, routes.connect(chat, io) { _, _, _ -> Idle() }.path)
            }
        }
    }

    @Test fun aNewMediaRequestSeparatesTwoBurstsEvenIfTheUserPauses() {
        var stalls = 0
        val flow = AutomaticRoutePlanner.Flow(Path.DIRECT, Idle(), true, 0L, { time },
            { if (it) stalls++ }, { _, _ -> })
        fun read(size: Int, ms: Long) {
            val start = time
            advance(ms)
            flow.delivered(size, start, time)
        }
        flow.sentFirstPacket()
        read(32, 20)
        repeat(2) {
            repeat(4) { read(32768, 20) }
            flow.sentRequest()
            read(32768, 3000)
        }
        assertEquals(0, stalls)
        repeat(4) { read(32768, 20) }
        read(32768, 3000)
        assertEquals(1, stalls)
    }

    @Test fun invalidAutomaticConfigurationNeverSilentlyStartsDirect() {
        val helper = HelperSettings("127.0.0.1", 8444, TlsFixture.pin, "")
        val other = HelperSettings("127.0.0.2", 8444, TlsFixture.pin, "")
        val primaryV6 = HelperSettings("2001:0db8::1", 8444, TlsFixture.pin, "")
        val sameV6 = HelperSettings("2001:db8::1", 8444, TlsFixture.pin, "")
        val provider = HelperConnectionProvider { error("No enrollment at start") }
        val secret = "37".repeat(16)
        for (config in listOf(
            EngineConfig(freePort(), secret, automaticHelper = true),
            EngineConfig(freePort(), secret, helper, backupHelper = other, backupHelperProvider = provider),
            EngineConfig(freePort(), secret, helper, automaticHelper = true, backupHelper = other),
            EngineConfig(freePort(), secret, primaryV6, automaticHelper = true, backupHelper = sameV6, backupHelperProvider = provider),
            EngineConfig(freePort(), secret, helper, automaticHelper = true, backupHelper = helper, backupHelperProvider = provider)
        )) {
            ProxyEngine(config, provider).use { engine ->
                assertEquals(EngineFailureCode.INVALID_CONFIGURATION, assertThrows(EngineException::class.java) {
                    engine.start()
                }.code)
            }
            assertEquals(EngineFailureCode.RUST_UNSUPPORTED_HELPER, assertThrows(EngineException::class.java) {
                RustProxyEngine(config).start()
            }.code)
        }
    }

    @Test fun unavailableDirectAndPrimaryUseOnlyBackupLeaseAndReportRealHelperReply() {
        verifyBackup(refreshDuringDirectSetup = false)
    }

    @Test fun softRouteRefreshDuringDirectSetupKeepsBackupAvailable() {
        verifyBackup(refreshDuringDirectSetup = true)
    }

    private fun verifyBackup(refreshDuringDirectSetup: Boolean) {
        val secret = "78".repeat(16)
        val token = "local-backup-token-".repeat(3)
        val dials = AtomicInteger()
        val leases = AtomicInteger()
        TlsFixture.server { peer ->
            assertEquals(token, readHelper(peer).toString(Charsets.UTF_8))
            assertEquals("kws2-1.web.telegram.org", readHelper(peer).toString(Charsets.US_ASCII))
            writeHelper(peer, "OK".toByteArray())
            assertEquals(64, readHelper(peer).size)
            writeHelper(peer, ByteArray(16))
            try { peer.getInputStream().read() } catch (_: java.net.SocketException) {}
        }.use { server ->
            val config = EngineConfig(freePort(), secret,
                helper = HelperSettings("127.0.0.2", freePort(), TlsFixture.pin, "x".repeat(40)),
                automaticHelper = true,
                backupHelper = HelperSettings("127.0.0.1", 8444, TlsFixture.pin, ""),
                backupHelperProvider = HelperConnectionProvider {
                    leases.incrementAndGet()
                    HelperSettings("127.0.0.1", server.port, TlsFixture.pin, token)
                })
            lateinit var engine: ProxyEngine
            engine = ProxyEngine(config, connector = { _, _ ->
                dials.incrementAndGet()
                if (refreshDuringDirectSetup) engine.refreshRoutes()
                throw ConnectException()
            })
            engine.use {
                engine.start()
                Socket("127.0.0.1", config.port).use { client ->
                    client.soTimeout = 8_500
                    client.getOutputStream().write(clientInit(hex(secret), TransportProtocol.INTERMEDIATE, -2))
                    assertEquals(16, client.getInputStream().exactly(16).size)
                    await { engine.snapshot().replies?.media == RouteKind.HELPER_TLS }
                    assertEquals(1, dials.get())
                    assertEquals(1, leases.get())
                    assertEquals(1L, engine.snapshot().helperConnections)
                    assertEquals(0L, engine.snapshot().directConnections)
                }
            }
            server.assertSuccess()
        }
    }
}

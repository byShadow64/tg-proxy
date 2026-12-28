package io.github.byshadow64.tgproxy.core

import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.ArrayDeque

/** Real local MTProto proxy. Call start/stop from a worker thread; stop is bounded. */
class ProxyEngine internal constructor(
    private val config: EngineConfig,
    private val listenerSocket: () -> ServerSocket,
    private val listener: (EngineEvent) -> Unit = {},
) : ProxyEngineController {
    constructor(config: EngineConfig, listener: (EngineEvent) -> Unit = {}) : this(config, ::ServerSocket, listener)

    private var helperConnectionProvider: HelperConnectionProvider? = null
    constructor(config: EngineConfig, helperConnectionProvider: HelperConnectionProvider, listener: (EngineEvent) -> Unit = {}) : this(config, listener) {
        this.helperConnectionProvider = helperConnectionProvider
    }
    private var connectorOverride: ((ClientHandshake, SessionIo) -> BinaryTransport)? = null
    internal constructor(config: EngineConfig, connector: (ClientHandshake, SessionIo) -> BinaryTransport, listener: (EngineEvent) -> Unit = {}) : this(config, listener) {
        connectorOverride = connector
    }
    private val lock = Any()
    @Volatile private var run: Run? = null
    private val active = AtomicInteger()
    private val total = AtomicLong()
    private val up = AtomicLong()
    private val down = AtomicLong()
    private val direct = AtomicLong()
    private val helper = AtomicLong()
    private val relays = AtomicLong()

    override fun start() {
        val secret = try {
            require(config.port in 1..65535 && config.maxConnections in 1..64)
            require(!config.automaticHelper || config.helper != null)
            require((config.backupHelper == null) == (config.backupHelperProvider == null))
            config.backupHelper?.let { backup ->
                require(config.automaticHelper && backup.token.isEmpty() && backup.port in 1..65535)
                require(HelperRegistryClient.numericIp(backup.host) == backup.host)
                require(HelperRegistryClient.numericIp(config.helper!!.host) != backup.host)
                HelperTransport.fingerprint(backup.fingerprintHex)
            }
            config.helper?.let {
                require(it.port in 1..65535 && it.host.length in 1..253 && it.host.all { c -> c.isLetterOrDigit() || c in ".:-" })
                val size = it.token.toByteArray(Charsets.UTF_8).size
                require(size <= 512 && (helperConnectionProvider != null || size >= 32))
                HelperTransport.fingerprint(it.fingerprintHex)
            }
            Obfuscated2.secret(config.secretHex)
        } catch (_: Exception) { throw EngineException(EngineFailureCode.INVALID_CONFIGURATION) }
        synchronized(lock) {
            if (run != null) throw EngineException(EngineFailureCode.ALREADY_RUNNING)
            val server = listenerSocket()
            try {
                // Linux/Android require both old and new listeners to opt in for immediate TIME_WAIT reuse.
                // SO_REUSEPORT is never enabled: an already active listener still owns this loopback port.
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), config.port), config.maxConnections)
            } catch (_: Exception) {
                try { server.close() } catch (_: Exception) {}
                throw EngineException(EngineFailureCode.PORT_UNAVAILABLE)
            }
            val next = Run(server, secret)
            // The default network may have changed while this service was stopped.
            // Do not carry process-wide positive DNS answers into a fresh run.
            BoundedDns.networkChanged()
            run = next
            next.start()
        }
        emit(EventCode.STARTED)
    }

    override fun stop() = stopRun(null)

    private fun stopRun(expected: Run?) {
        val previous = synchronized(lock) {
            val running = run ?: return
            // A late acceptor from a retired run must not tear down its replacement.
            if (expected != null && running !== expected) return
            // A concurrent Stop or Start must see the listener retired before the run is cleared.
            running.closeListener()
            run = null
            running
        }
        previous.close()
        emit(EventCode.STOPPED)
    }

    /** Retire obsolete upstreams without replacing the loopback listener or applied configuration. */
    override fun networkChanged() {
        val current = synchronized(lock) { run } ?: return
        current.networkChanged()
    }

    override fun refreshRoutes() {
        val current = synchronized(lock) { run } ?: return
        current.refreshRoutes()
    }

    override fun snapshot() = EngineStats(
        state = if (run == null) EngineState.STOPPED else EngineState.RUNNING,
        port = if (run == null) 0 else config.port,
        activeConnections = active.get(), totalConnections = total.get(), bytesUp = up.get(), bytesDown = down.get(),
        directConnections = direct.get(), helperConnections = helper.get(),
        relayConnections = relays.get(), replies = run?.replies?.snapshot(),
    )

    // Each admitted session keeps its own network's counters even during a late write.
    // No listener callbacks, timers or extra allocations on the transfer path.
    private class Replies {
        private val bytes = AtomicLong()
        @Volatile private var chat: RouteKind? = null
        @Volatile private var media: RouteKind? = null

        fun delivered(isMedia: Boolean, route: RouteKind, count: Int) {
            if (isMedia) media = route else chat = route
            bytes.addAndGet(count.toLong())
        }

        fun snapshot() = RouteReplies(bytes.get(), chat, media)
    }

    private fun emit(code: EventCode, handshake: ClientHandshake? = null, route: RouteKind? = null, stage: EngineStage? = null, selected: DirectRoute? = null, handshakeFailure: HandshakeFailure? = null) {
        val strategy = selected?.let { RouteStrategy.valueOf(it.strategy.name) }
        val relayIndex = selected?.takeIf { it.strategy == DirectStrategy.RELAY_WSS }?.let { selectedRoute ->
            WssRelayCatalog.domains.indexOfFirst { selectedRoute.domain == "kws${selectedRoute.dc}.$it" }.takeIf { it >= 0 }
        }
        try { listener(EngineEvent(code, active.get(), handshake?.dc ?: selected?.dc, handshake?.media ?: selected?.media ?: false, route, stage, strategy, relayIndex, handshakeFailure)) } catch (_: Exception) {}
    }

    private inner class Run(val server: ServerSocket, val secret: ByteArray) : AutoCloseable {
        @Volatile var replies = Replies()
        val slots = Semaphore(config.maxConnections)
        val directRoutes = DirectRoutePlanner(onAttemptFailure = { failed, stage ->
            emit(EventCode.ROUTE_ATTEMPT_FAILED, stage = stage, selected = failed)
        })
        private val automatic = if (config.automaticHelper)
            AutomaticRoutePlanner(config.backupHelper != null, config.networkClass) else null
        val sessions = ConcurrentHashMap.newKeySet<SessionIo>()
        val transports = ConcurrentHashMap<SessionIo, BinaryTransport>()
        val workers = boundedExecutor(config.maxConnections, "session")
        val uplinks = boundedExecutor(config.maxConnections, "uplink")
        val watchdog = ScheduledThreadPoolExecutor(1, daemonFactory("deadline")).apply { removeOnCancelPolicy = true }
        private var watchdogTask: ScheduledFuture<*>? = null
        private var watchdogPeriodMs = 0L
        private val onShortDeadline = { synchronized(this) { scheduleWatchdog(WATCHDOG_MS) } }
        val keepAlives = java.util.concurrent.ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64), daemonFactory("keepalive"), ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
        val acceptor = Thread({
            try { accept() } finally { stopRun(this) }
        }, "tgproxy-listener").apply { isDaemon = true }
        @Volatile var closing = false

        fun networkChanged() {
            val obsolete = synchronized(this) {
                if (closing) return
                refreshRoutes(replaced = true)
                replies = Replies()
                sessions.toList()
            }
            // Sessions accepted after the snapshot use the new caches and stay alive.
            // finish is idempotent with the worker/Stop cleanup, including its slot release.
            obsolete.forEach(::finish)
        }

        @Synchronized fun refreshRoutes(replaced: Boolean = false) {
            if (closing) return
            BoundedDns.networkChanged(replaced)
            directRoutes.networkChanged(replaced)
            automatic?.networkChanged(replaced)
        }

        fun start() = acceptor.start()

        private fun checkSessions() {
            val now = System.nanoTime(); sessions.forEach { it.expire(now) }
            transports.forEach { (io, transport) ->
                if (!io.closed && transport.claimKeepAlive(now)) try {
                    keepAlives.execute { try { if (!io.closed) transport.keepAlive() } catch (_: Exception) { io.close() } }
                } catch (_: RejectedExecutionException) { /* Bounded best-effort keepalive; never block the deadline watchdog. */ }
            }
            synchronized(this) {
                // Idle relays need a wakeup for their next Ping or missing Pong,
                // not ten wakeups per second for the whole connection lifetime.
                var interval = IDLE_WATCHDOG_MS
                val checkedAt = System.nanoTime()
                for (io in sessions) {
                    val transport = transports[io]
                    if (transport == null || io.hasDeadline()) {
                        interval = WATCHDOG_MS
                        break
                    }
                    val due = TimeUnit.NANOSECONDS.toMillis(transport.keepAliveDelayNanos(checkedAt))
                    interval = minOf(interval, due.coerceAtLeast(WATCHDOG_MS))
                }
                scheduleWatchdog(interval)
            }
        }

        // The Run lock serializes watchdog changes with admission and removal of sessions.
        private fun scheduleWatchdog(periodMs: Long) {
            if (closing || sessions.isEmpty() || watchdogPeriodMs == periodMs) return
            watchdogTask?.cancel(false)
            watchdogPeriodMs = periodMs
            watchdogTask = watchdog.scheduleAtFixedRate(::checkSessions, periodMs, periodMs, TimeUnit.MILLISECONDS)
        }

        private fun cancelWatchdog() {
            watchdogTask?.cancel(false)
            watchdogTask = null
            watchdogPeriodMs = 0L
        }

        private fun accept() {
            var failures = 0
            while (!closing) {
                val client = try { server.accept() } catch (_: java.io.IOException) {
                    // A client may disappear during accept. Back off on transient errors,
                    // but retire a permanently broken listener instead of spinning.
                    if (closing || server.isClosed || failures >= 3) break
                    try { Thread.sleep(50L shl failures++) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                    continue
                } catch (_: Exception) { break }
                failures = 0
                total.incrementAndGet()
                if (closing || !slots.tryAcquire()) {
                    try { client.close() } catch (_: Exception) {}
                    if (!closing) emit(EventCode.CONNECTION_LIMIT)
                    continue
                }
                val io = SessionIo(onShortDeadline = onShortDeadline)
                io.track(client)
                val networkReplies = synchronized(this) {
                    if (closing) { io.close(); slots.release(); return }
                    sessions.add(io); active.incrementAndGet()
                    scheduleWatchdog(WATCHDOG_MS)
                    replies
                }
                emit(EventCode.CONNECTION_OPENED)
                try { workers.execute { session(client, io, networkReplies) } }
                catch (_: RejectedExecutionException) {
                    if (!closing) emit(EventCode.CONNECTION_LIMIT)
                    finish(io)
                }
            }
        }

        private fun finish(io: SessionIo) {
            io.close()
            transports.remove(io)
            synchronized(this) {
                if (!sessions.remove(io)) return
                active.decrementAndGet(); slots.release()
                if (sessions.isEmpty()) cancelWatchdog()
            }
            if (io.timedOut && !closing) emit(EventCode.TIMEOUT, stage = io.failureStage)
            emit(EventCode.CONNECTION_CLOSED)
        }

        private fun session(client: Socket, io: SessionIo, networkReplies: Replies) {
            var transport: BinaryTransport? = null
            var flow: AutomaticRoutePlanner.Flow? = null
            val replyGate = Any()
            var firstReplySeen = false
            var firstReplyArmed = false
            var clientDisconnected = false
            var relayWritten = false
            var upstreamClosedBeforeReply = false
            var interruptedTransfer = false
            fun sentClientPacket() = synchronized(replyGate) {
                flow?.sentRequest()
                if (!firstReplySeen && !firstReplyArmed) {
                    flow?.sentFirstPacket()
                    io.expectFirstReply()
                    firstReplyArmed = true
                }
            }
            try {
                val input = try {
                    client.tcpNoDelay = true
                    client.getInputStream()
                } catch (_: java.net.SocketException) { return }
                val init = io.readClientInit(client, input) ?: return
                if (closing || io.closed) return
                val inspected = Obfuscated2.inspect(init, secret)
                val handshake = inspected.handshake
                if (handshake == null) { emit(EventCode.INVALID_HANDSHAKE, stage = EngineStage.CLIENT_HANDSHAKE, handshakeFailure = inspected.failure); return }
                if (!TelegramRelayPolicy.supportsDc(handshake.dc)) { emit(EventCode.UNSUPPORTED_DC); return }
                if (config.helper != null && automatic == null) LocalConnectionCheck.helperSetup(client, io)
                emit(EventCode.CLIENT_READY, handshake)
                val output = client.getOutputStream()
                client.soTimeout = 0 // A quiet direction is normal while Telegram transfers on the other one.
                val relay = Obfuscated2.relayInit(handshake)
                val crypto = Obfuscated2.context(handshake, secret, relay)
                val upstream = ArrayBlockingQueue<BinaryTransport>(1)
                // Watch client EOF while dialing instead of holding abandoned Telegram attempts until setup ends.
                // Fill up to two encrypted blocks regardless of TCP fragmentation. The normal read
                // buffer can also probe for EOF at the exact limit without another allocation.
                client.soTimeout = 100
                uplinks.execute {
                    val splitter = MsgSplitter(handshake.protocol)
                    val pending = ArrayDeque<ByteArray>()
                    try {
                        var buffer = ByteArray(STREAM_CHUNK_BYTES)
                        var buffered = 0
                        var destination: BinaryTransport? = null
                        fun forward(chunk: ByteArray, count: Int, writer: BinaryTransport) {
                            val plain = crypto.clientDecrypt.update(chunk, count)
                            val before = splitter.completedPackets
                            splitter.split(crypto.telegramEncrypt.update(plain), plain).forEach(writer::send)
                            if (splitter.completedPackets > before) sentClientPacket()
                            up.addAndGet(count.toLong())
                        }
                        while (!io.closed) {
                            if (destination == null) {
                                // With a request queued, wait for the relay instead of blocking
                                // on a second client read. Telegram may be waiting for our reply.
                                destination = if (pending.isEmpty() && buffered == 0) upstream.poll()
                                    else upstream.poll(50, TimeUnit.MILLISECONDS)
                                if (io.closed) break
                                if (destination != null) {
                                    client.soTimeout = 0
                                    while (pending.isNotEmpty()) {
                                        val chunk = pending.removeFirst()
                                        forward(chunk, chunk.size, destination)
                                    }
                                    if (buffered > 0) {
                                        forward(buffer, buffered, destination)
                                        buffered = 0
                                    }
                                } else if (pending.size == 2 && buffered > 0) continue
                            }
                            // At the cap a single lookahead byte distinguishes a disconnected client
                            // from a sender that must be backpressured until the route is ready.
                            val capacity = if (pending.size == 2) 1 else buffer.size - buffered
                            val count = try { input.read(buffer, buffered, capacity) }
                            catch (_: SocketTimeoutException) { continue }
                            catch (_: java.io.IOException) {
                                synchronized(replyGate) { if (!io.closed) clientDisconnected = true }
                                break
                            }
                            if (count < 0) {
                                // The client may cancel its request while the server is still
                                // preparing a perfectly valid reply. Don't penalize that route.
                                synchronized(replyGate) { if (!io.closed) clientDisconnected = true }
                                if (!io.closed) destination?.let { splitter.flush().forEach(it::send) }
                                break
                            }
                            if (count == 0) continue
                            if (destination == null) {
                                // Briefly probe for client cancellation between relay waits.
                                if (pending.isEmpty() && buffered == 0) client.soTimeout = 1
                                buffered += count
                                if (buffered == buffer.size) {
                                    pending.addLast(buffer)
                                    buffer = ByteArray(STREAM_CHUNK_BYTES)
                                    buffered = 0
                                }
                            } else forward(buffer, count, destination)
                        }
                    } catch (failure: Exception) { reportFailure(failure, io) }
                    finally { pending.clear(); splitter.close(); io.close() }
                }
                fun directConnection(attempt: SessionIo, budget: Int) =
                    connectorOverride?.invoke(handshake, attempt) ?: directRoutes.connect(handshake, attempt, budget.toLong())
                fun helperConnection(settings: HelperSettings, provider: HelperConnectionProvider?, attempt: SessionIo, budget: Int) =
                    HelperTransport.open(settings, provider, domains(handshake).first(), attempt, budget) {
                        emit(EventCode.HELPER_BUSY_RETRY, handshake, RouteKind.HELPER_TLS, EngineStage.HELPER_AUTH)
                    }
                val selection = automatic?.connect(handshake, io) { path, attempt, budget ->
                    when (path) {
                        AutomaticRoutePlanner.Path.DIRECT -> directConnection(attempt, budget)
                        AutomaticRoutePlanner.Path.PRIMARY -> helperConnection(config.helper!!, helperConnectionProvider, attempt, budget)
                        AutomaticRoutePlanner.Path.BACKUP -> helperConnection(config.backupHelper!!, config.backupHelperProvider, attempt, budget)
                    }
                }
                flow = selection
                val connected = selection?.transport ?: if (config.helper != null)
                    helperConnection(config.helper, helperConnectionProvider, io, 8_000)
                else directConnection(io, 8_000)
                transport = connected
                val route = synchronized(this) {
                    // Serialize acceptance and its event with Stop. A late connector cannot
                    // publish a route after its session was retired. Network I/O stays outside.
                    if (io.closed || closing) throw EOFException()
                    transports[io] = connected
                    io.clearSetupFailure()
                    val selectedRoute = when {
                        config.helper != null && selection?.path != AutomaticRoutePlanner.Path.DIRECT -> RouteKind.HELPER_TLS
                        (connected as? RoutedTransport)?.route?.strategy == DirectStrategy.RELAY_WSS -> RouteKind.RELAY_WSS
                        else -> RouteKind.DIRECT_WSS
                    }
                    when (selectedRoute) { RouteKind.DIRECT_WSS -> direct.incrementAndGet(); RouteKind.RELAY_WSS -> relays.incrementAndGet(); RouteKind.HELPER_TLS -> helper.incrementAndGet() }
                    emit(EventCode.ROUTE_CONNECTED, handshake, selectedRoute, selected = (connected as? RoutedTransport)?.route)
                    selectedRoute
                }
                connected.send(relay)
                relayWritten = true
                upstream.add(connected)
                val reply = ReplyBuffer(crypto.telegramDecrypt, crypto.clientEncrypt)
                while (!io.closed) {
                    val readStart = if (selection != null && handshake.media) System.nanoTime() else 0L
                    val data = try {
                        connected.receive()
                    } catch (failure: Exception) {
                        // A reset can arrive immediately after the relay init, before the
                        // client has sent enough to arm the first-reply watchdog. Treat it
                        // like upstream EOF, but never penalize a locally cancelled session.
                        if (!io.closed) {
                            upstreamClosedBeforeReply = true
                            interruptedTransfer = failure is java.io.IOException
                        }
                        throw failure
                    }
                    if (data == null) {
                        if (!io.closed) {
                            upstreamClosedBeforeReply = true
                            interruptedTransfer = connected.incompleteFrame
                            if (synchronized(replyGate) { !firstReplySeen && !clientDisconnected }) emit(
                                EventCode.UPSTREAM_UNAVAILABLE, handshake, route, EngineStage.FIRST_REPLY,
                                selected = (connected as? RoutedTransport)?.route,
                            )
                        }
                        break
                    }
                    val substantive = data.isNotEmpty() && connected.substantiveReply(data)
                    val readEnd = if (selection != null && substantive) System.nanoTime() else 0L
                    val first = substantive && synchronized(replyGate) {
                        if (firstReplySeen) false else {
                            firstReplySeen = true; io.receivedFirstReply()
                            true
                        }
                    }
                    reply.encode(data)
                    try {
                        io.operation("client-write", WRITE_TIMEOUT_MS) { reply.writeTo(output); output.flush() }
                    } catch (_: java.io.IOException) {
                        // On seek the first sign of local cancellation may be a failed
                        // Quick ACK write, before the upload thread sees the reset.
                        synchronized(replyGate) {
                            if (!io.timedOut || io.failureStage == EngineStage.WRITE) clientDisconnected = true
                        }
                        break
                    }
                    down.addAndGet(data.size.toLong())
                    if (substantive) {
                        if (first) (connected as? RoutedTransport)?.confirmedResponse()
                        networkReplies.delivered(handshake.media, route, data.size)
                        selection?.delivered(data.size, readStart, readEnd)
                    }
                }
            } catch (failure: Exception) { reportFailure(failure, io) }
            finally {
                synchronized(replyGate) {
                    if (!firstReplySeen && !clientDisconnected &&
                        (firstReplyArmed || upstreamClosedBeforeReply || (!relayWritten && !io.closed))) {
                        (transport as? RoutedTransport)?.failedFirstReply()
                        if (!closing) flow?.failedFirstReply()
                    } else if (firstReplySeen && !closing && !clientDisconnected) {
                        // Only an upstream reset, truncated frame or frame timeout
                        // counts. A seek or slow loopback writer is not route loss.
                        val expired = io.timedOut && io.failureStage == EngineStage.FRAME_PROGRESS
                        if (expired || interruptedTransfer) flow?.upstreamInterrupted(expired)
                    }
                }
                try { transport?.close() } catch (_: Exception) {}; finish(io)
            }
        }

        private fun reportFailure(failure: Exception, io: SessionIo) {
            if (closing || io.closed) return
            val code = when (failure) {
                is PinMismatchException -> EventCode.HELPER_PIN_MISMATCH
                is HelperRejectedException -> failure.code
                is ProtocolException -> EventCode.PROTOCOL_ERROR
                is SocketTimeoutException -> EventCode.TIMEOUT
                is RejectedExecutionException -> EventCode.CONNECTION_LIMIT
                is EOFException -> when (io.failureStage) {
                    EngineStage.HELPER_AUTH -> EventCode.HELPER_DISCONNECTED
                    EngineStage.TLS -> EventCode.UPSTREAM_UNAVAILABLE
                    else -> return
                }
                is java.io.IOException -> if (io.failureStage == EngineStage.HELPER_AUTH)
                    EventCode.HELPER_DISCONNECTED else EventCode.UPSTREAM_UNAVAILABLE
                else -> EventCode.UPSTREAM_UNAVAILABLE
            }
            emit(code, stage = io.failureStage)
        }

        fun closeListener() {
            try { server.close() } catch (_: Exception) {}
        }

        override fun close() {
            val joinDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            synchronized(this) {
                closing = true
                cancelWatchdog()
            }
            sessions.forEach { it.close() }
            directRoutes.close()
            workers.shutdownNow(); uplinks.shutdownNow(); watchdog.shutdownNow(); keepAlives.shutdownNow()
            // Service destruction can call stop on Android's main thread. Close owned sockets
            // immediately, then share one short join budget instead of accumulating five waits.
            // Native DNS or third-party I/O can ignore interruption; their late results are
            // discarded by the closed SessionIo, not reported as terminated threads here.
            try {
                val remaining = joinDeadline - System.nanoTime()
                if (remaining > 0 && Thread.currentThread() !== acceptor) TimeUnit.NANOSECONDS.timedJoin(acceptor, remaining)
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            for (executor in listOf(workers, uplinks, watchdog, keepAlives)) {
                val remaining = joinDeadline - System.nanoTime()
                if (remaining <= 0) break
                try { executor.awaitTermination(remaining, TimeUnit.NANOSECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
            sessions.toList().forEach { finish(it) }
            secret.fill(0)
        }
    }

    companion object {
        private const val WATCHDOG_MS = 100L
        private fun domains(handshake: ClientHandshake): List<String> {
            val primary = TelegramRelayPolicy.officialDomain(handshake.dc, handshake.media)
            return if (handshake.media) listOf(primary, TelegramRelayPolicy.officialDomain(handshake.dc, false)) else listOf(primary)
        }
        private fun daemonFactory(kind: String) = ThreadFactory { task -> Thread(task, "tgproxy-$kind").apply { isDaemon = true } }
        internal fun boundedExecutor(limit: Int, kind: String): ThreadPoolExecutor = ThreadPoolExecutor(
            limit, limit, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(limit), daemonFactory(kind),
            ThreadPoolExecutor.AbortPolicy(),
        )
    }
}

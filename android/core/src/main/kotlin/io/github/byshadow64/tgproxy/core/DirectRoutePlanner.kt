package io.github.byshadow64.tgproxy.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal enum class DirectStrategy { OFFICIAL_DNS, FIXED_IP, FRONTED_IP, RELAY_WSS }
internal data class DirectRoute(val dc: Int, val media: Boolean, val domain: String, val host: String, val strategy: DirectStrategy)

/** Only authenticated setup races; client init/payload is sent once to the selected winner. */
internal class RoutedTransport(
    val delegate: BinaryTransport, val route: DirectRoute, private val planner: DirectRoutePlanner,
    private val networkGeneration: Long, private val dialId: Long,
) : BinaryTransport {
    fun confirmedResponse() = planner.confirm(route, networkGeneration, dialId)
    fun failedFirstReply() = planner.fail(route, networkGeneration, dialId = dialId)
    override fun send(bytes: ByteArray) = delegate.send(bytes)
    override fun receive() = delegate.receive()
    override fun substantiveReply(chunk: ByteArray) = delegate.substantiveReply(chunk)
    override val incompleteFrame get() = delegate.incompleteFrame
    override val proactivePing get() = delegate.proactivePing
    override fun keepAliveDelayNanos(nowNanos: Long) = delegate.keepAliveDelayNanos(nowNanos)
    override fun claimKeepAlive(nowNanos: Long) = delegate.claimKeepAlive(nowNanos)
    override fun keepAlive() = delegate.keepAlive()
    override fun close() = delegate.close()
}

internal class DirectRoutePlanner(
    connector: ((DirectRoute, SessionIo) -> BinaryTransport)? = null,
    private val now: () -> Long = System::nanoTime,
    private val setupTimeoutMillis: Long = 8_000,
    private val useRelays: Boolean = true,
    private val hedgeMillis: Long? = null,
    private val setupNowNanos: () -> Long = System::nanoTime,
    private val onAttemptFailure: (DirectRoute, EngineStage?) -> Unit = { _, _ -> },
) : AutoCloseable {
    private val connectRoute = connector ?: { route: DirectRoute, io: SessionIo ->
        WebSocketTransport.connect(route.host, route.domain, io, sni = if (route.strategy == DirectStrategy.FRONTED_IP) "sprinthost.ru" else null)
    }
    private val preferred = mutableMapOf<Pair<Int, Boolean>, DirectRoute>()
    private var sequence = 0L
    private val confirmed = mutableMapOf<DirectRoute, Long>()
    private val failedUntil = mutableMapOf<DirectRoute, Long>()
    private val relayLimitedUntil = mutableMapOf<String, Long>()
    private var relayOffset = 0
    private var networkGeneration = 0L
    @Synchronized fun networkChanged(replaced: Boolean = true) {
        networkGeneration++
        preferred.clear()
        confirmed.clear()
        failedUntil.clear()
        if (replaced) relayLimitedUntil.clear()
    }
    private val executor by lazy {
        ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(256), { task ->
            Thread(task, "tgproxy-dial").apply { isDaemon = true }
        }, ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    }
    private class Attempt(val route: DirectRoute, val io: SessionIo) {
        val transport = AtomicReference<BinaryTransport?>()
        @Volatile var started = false
        var failureReported = false // Owned by the connect loop, never by the dial worker.
        lateinit var task: FutureTask<Attempt>
    }

    fun connect(handshake: ClientHandshake, io: SessionIo, budgetMillis: Long = setupTimeoutMillis): RoutedTransport =
        io.operation("route-setup", minOf(budgetMillis, setupTimeoutMillis).toInt()) {
        val (generation, routes, dialId) = synchronized(this) {
            Triple(networkGeneration, plan(handshake), ++sequence)
        }
        val completed = ArrayBlockingQueue<FutureTask<Attempt>>(4)
        val attempts = mutableListOf<Attempt>()
        val deadline = setupNowNanos() + TimeUnit.MILLISECONDS.toNanos(minOf(budgetMillis, setupTimeoutMillis))
        var next = 0; var running = 0; var nextLaunch = 0L
        var selected: Attempt? = null
        var setupTimedOut = false
        fun reportFailure(attempt: Attempt, rateLimited: Boolean = false) {
            if (attempt.failureReported) return
            attempt.failureReported = true
            synchronized(this) {
                if (generation != networkGeneration) return
                if (!rateLimited && (confirmed[attempt.route] ?: 0L) > dialId) return
                fail(attempt.route, generation, rateLimited, dialId)
            }
            try { onAttemptFailure(attempt.route, attempt.io.failureStage) } catch (_: Exception) {}
        }
        var last: Exception = java.net.ConnectException()
        try {
            while (true) {
                if (io.closed) { setupTimedOut = io.timedOut; throw java.io.EOFException() }
                val remaining = deadline - setupNowNanos()
                if (remaining <= 0) { setupTimedOut = true; throw java.net.SocketTimeoutException() }
                if (next < routes.size && (running == 0 || setupNowNanos() >= nextLaunch)) {
                    val attempt = Attempt(routes[next++], io.child())
                    attempt.task = object : FutureTask<Attempt>(Callable {
                        try {
                            // Another session can cool this route or its relay host while
                            // we wait. A skipped or expired queue entry must not extend the pause.
                            synchronized(this@DirectRoutePlanner) {
                                if (io.closed || attempt.io.closed) throw java.io.EOFException()
                                if (deadline - setupNowNanos() <= 0) throw java.net.SocketTimeoutException()
                                if (coolingDown(attempt.route, now())) throw java.net.ConnectException()
                                attempt.started = true
                            }
                            val connected = connectRoute(attempt.route, attempt.io)
                            attempt.transport.set(connected)
                            if (io.closed || attempt.io.closed) { connected.close(); throw java.io.EOFException() }
                            attempt
                        } catch (failure: Exception) {
                            // A full or retired local DNS queue says nothing about the remote endpoint.
                            if (failure is RejectedExecutionException || failure is CancellationException) attempt.started = false
                            attempt.io.close()
                            throw failure
                        }
                    }) { override fun done() { completed.offer(this) } }
                    attempts += attempt
                    try { executor.execute(attempt.task); running++ }
                    catch (failure: RejectedExecutionException) { attempt.io.close(); last = failure }
                    // Give cold media a head start on the existing strict TLS fallback.
                    // Keep the normal delay on a proven route or a busy dial queue.
                    val hedge = hedgeMillis ?: if (handshake.media && next == 1 &&
                        attempt.route.strategy == DirectStrategy.OFFICIAL_DNS &&
                        routes.getOrNull(next)?.strategy == DirectStrategy.FIXED_IP && executor.queue.isEmpty() &&
                        synchronized(this) { preferred[handshake.dc to true] == null }
                    ) 75L else 150L
                    nextLaunch = setupNowNanos() + TimeUnit.MILLISECONDS.toNanos(hedge)
                }
                if (running == 0 && next == routes.size) throw last
                val untilHedge = if (next < routes.size) (nextLaunch - setupNowNanos()).coerceAtLeast(1) else remaining
                val task = completed.poll(minOf(remaining, untilHedge, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS) ?: continue
                running--
                try {
                    val result = task.get()
                    if (io.closed || result.io.closed) throw java.io.EOFException()
                    if (deadline - setupNowNanos() <= 0) {
                        setupTimedOut = true
                        throw java.net.SocketTimeoutException()
                    }
                    result.io.activateTransfer(); selected = result
                    return@operation RoutedTransport(result.transport.get()!!, result.route, this, generation, dialId)
                } catch (failure: java.util.concurrent.ExecutionException) {
                    last = failure.cause as? Exception ?: java.io.IOException()
                    attempts.firstOrNull { it.task === task }?.let {
                        if (!io.closed && it.started) reportFailure(it, last is WebSocketRateLimited)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") throw java.io.EOFException()
        } finally {
            // A whole-setup timeout is a real failure for started, unanswered dials.
            // Queue wait and canceled race losers say nothing about endpoint health.
            // Without this distinction blackholed endpoints bypassed the cooldown on
            // every new Telegram connection as soon as the shared deadline expired.
            if (selected == null && (setupTimedOut || io.timedOut)) {
                attempts.filter { it.started && it.transport.get() == null }.forEach(::reportFailure)
            }
            attempts.filter { it !== selected }.forEach {
                it.io.close(); try { it.transport.get()?.close() } catch (_: Exception) {}; it.task.cancel(true)
            }
            executor.purge()
        }
    }

    @Synchronized fun confirm(route: DirectRoute, generation: Long = networkGeneration, dialId: Long? = null) {
        if (generation != networkGeneration) return
        val id = dialId ?: ++sequence
        if ((confirmed[route] ?: 0L) > id) return
        confirmed[route] = id
        val target = route.dc to route.media
        if ((preferred[target]?.let { confirmed[it] } ?: 0L) <= id) preferred[target] = route
        failedUntil.remove(route)
    }
    @Synchronized fun fail(
        route: DirectRoute, generation: Long = networkGeneration, rateLimited: Boolean = false, dialId: Long = Long.MAX_VALUE,
    ) {
        if (generation != networkGeneration) return
        // A delayed setup failure or missing first reply must not revoke a newer
        // real response. Explicit HTTP 429 always retains its host-wide scope.
        if (!rateLimited && (confirmed[route] ?: 0L) > dialId) return
        val retryAt = now() + TimeUnit.SECONDS.toNanos(30)
        failedUntil[route] = retryAt
        // The same relay hostname serves chat and media. HTTP 429 applies to
        // both, while ordinary failures can be specific to the route.
        if (rateLimited && route.strategy == DirectStrategy.RELAY_WSS) relayLimitedUntil[route.host] = retryAt
        if (preferred[route.dc to route.media] == route) preferred.remove(route.dc to route.media)
    }
    private fun coolingDown(route: DirectRoute, current: Long) =
        (failedUntil[route] ?: Long.MIN_VALUE) > current ||
            (route.strategy == DirectStrategy.RELAY_WSS && (relayLimitedUntil[route.host] ?: Long.MIN_VALUE) > current)

    @Synchronized fun plan(handshake: ClientHandshake): List<DirectRoute> {
        // Repeat admission at this boundary: no caller may construct arbitrary DC hostnames.
        val domain = TelegramRelayPolicy.officialDomain(handshake.dc, handshake.media)
        val official = DirectRoute(handshake.dc, handshake.media, domain, domain, DirectStrategy.OFFICIAL_DNS)
        val fixedFirst = !handshake.media && handshake.dc in intArrayOf(2, 4)
        val candidates = mutableListOf<DirectRoute>()
        if (fixedFirst) candidates += DirectRoute(handshake.dc, handshake.media, domain, "149.154.167.220", DirectStrategy.FIXED_IP)
        // Always try the official resolver path, including chat DCs with a fixed IPv4 preference.
        candidates += official
        val numericStrategy = if (handshake.media) DirectStrategy.FIXED_IP else DirectStrategy.FRONTED_IP
        candidates += DirectRoute(handshake.dc, handshake.media, domain, "149.154.167.220", numericStrategy)
        if (useRelays) {
            val offset = relayOffset++ and Int.MAX_VALUE
            // Keep the small catalog available to the breaker, while each session still dials at most four routes.
            repeat(WssRelayCatalog.domains.size) {
                val relay = "kws${handshake.dc}.${WssRelayCatalog.domains[(offset + it) % WssRelayCatalog.domains.size]}"
                candidates += DirectRoute(handshake.dc, handshake.media, relay, relay, DirectStrategy.RELAY_WSS)
            }
        }
        val cached = preferred[handshake.dc to handshake.media]
        if (cached != null) { candidates.remove(cached); candidates.add(0, cached) }
        val current = now()
        failedUntil.entries.removeIf { it.value <= current }
        relayLimitedUntil.entries.removeIf { it.value <= current }
        // An empty healthy set is a failure, not permission to bypass every endpoint's cooldown.
        return candidates.distinct().filterNot { coolingDown(it, current) }.take(4)
    }

    override fun close() { executor.shutdownNow() }
}

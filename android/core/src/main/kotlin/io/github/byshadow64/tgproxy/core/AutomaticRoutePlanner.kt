package io.github.byshadow64.tgproxy.core

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.SSLException

/** One decision per new Telegram socket. Never sends traffic just to measure a route. */
internal class AutomaticRoutePlanner(
    private val backup: Boolean,
    private val networkClass: () -> NetworkClass,
    private val now: () -> Long = System::nanoTime,
) {
    enum class Path { DIRECT, PRIMARY, BACKUP }
    private data class Target(val dc: Int, val media: Boolean)
    private class Sample {
        var tried: Long? = null
        var blockedUntil: Long? = null
        var latencyMs: Double? = null
        var transferMs: Double? = null
    }
    private class Scores(val target: Target, var preferred: Path) {
        val samples = Path.entries.associateWith { Sample() }
        var lastComparison: Long? = null
    }

    private data class Hint(val path: Path, val expires: Long)
    // Only admitted DCs and coarse connection types are used as keys. No network
    // names, addresses, client traffic or credentials survive a network switch.
    private val hints = mutableMapOf<Pair<NetworkClass, Target>, Hint>()
    private val scores = mutableMapOf<Target, Scores>()
    private var network = currentNetwork()
    @Volatile private var generation = 0L

    private fun currentNetwork() = try { networkClass() } catch (_: Exception) { NetworkClass.UNKNOWN }

    @Synchronized fun networkChanged(replaced: Boolean = true) {
        if (replaced) generation++
        scores.clear()
        network = currentNetwork()
    }

    /** Give the other path one real connection on cold start and an occasional
     * new sample. The reserve server is used only if both normal paths fail. */
    @Synchronized private fun choose(target: Target, expected: Long, remaining: Set<Path>): Triple<Scores, Path, Int>? {
        if (generation != expected) throw EOFException()
        val at = now()
        // A DNS or validation refresh invalidates old measurements, not the
        // pending connection. Keep its original deadline and unused paths.
        val state = scores.getOrPut(target) {
            val hint = hints[network to target]?.takeIf { it.expires - at > 0 }
            Scores(target, hint?.path ?: Path.DIRECT)
        }
        val choices = remaining.filter { path ->
            state.samples.getValue(path).blockedUntil?.let { it - at > 0 } != true
        }
        val preferred = state.preferred
        val other = if (preferred == Path.DIRECT) Path.PRIMARY else Path.DIRECT
        val lastOther = state.samples.getValue(other).tried
        // A winning comparison may flip the preferred route. Don't immediately
        // resample the old winner just because its last session predates the flip.
        val comparisonDue = state.lastComparison?.let { at - it >= RESAMPLE_NS } ?: true
        val tryOther = state.samples.getValue(preferred).tried != null &&
            (lastOther == null || (comparisonDue && at - lastOther >= RESAMPLE_NS))
        val path = when {
            other in choices && (tryOther || preferred !in choices) -> other
            preferred in choices -> preferred
            Path.BACKUP in choices -> Path.BACKUP
            else -> return null
        }
        if (path == other && preferred in choices) state.lastComparison = at
        state.samples.getValue(path).tried = at
        return Triple(state, path, choices.size)
    }

    @Synchronized private fun failed(state: Scores, path: Path) {
        if (scores[state.target] !== state) return
        val sample = state.samples.getValue(path)
        sample.blockedUntil = now() + RETRY_NS
        sample.latencyMs = null
        sample.transferMs = null
        if (path == state.preferred) {
            state.preferred = if (path == Path.DIRECT) Path.PRIMARY else Path.DIRECT
            hints.remove(network to state.target)
        }
    }

    @Synchronized private fun measured(state: Scores, path: Path, latency: Double?, transfer: Double?) {
        if (scores[state.target] !== state || path == Path.BACKUP) return
        val sample = state.samples.getValue(path)
        val at = now()
        if (sample.blockedUntil?.let { it - at > 0 } == true) return
        fun smooth(old: Double?, next: Double) = if (old == null) next else (old * 3 + next) / 4
        if (latency != null) sample.latencyMs = smooth(sample.latencyMs, latency)
        if (transfer != null) sample.transferMs = smooth(sample.transferMs, transfer)
        val direct = state.samples.getValue(Path.DIRECT)
        val helper = state.samples.getValue(Path.PRIMARY)
        // Estimate time for a 512 KiB burst only after measuring BOTH routes.
        // Require a material improvement to avoid oscillation on comparable links.
        val speeds = state.target.media && direct.transferMs != null && helper.transferMs != null
        fun Sample.cost() = (latencyMs ?: Double.POSITIVE_INFINITY) + if (speeds) transferMs!! else 0.0
        if (direct.cost() < helper.cost() * 0.85) state.preferred = Path.DIRECT
        if (helper.cost() < direct.cost() * 0.85) state.preferred = Path.PRIMARY
        if (network != NetworkClass.UNKNOWN) {
            hints[network to state.target] = Hint(state.preferred, at + REMEMBER_NS)
        }
    }

    /** Setup is sequential and shares the same total deadline as a normal route.
     * Each dial has its own child so an expired dial never closes the client. */
    fun connect(handshake: ClientHandshake, io: SessionIo,
                open: (Path, SessionIo, Int) -> BinaryTransport): Flow {
        TelegramRelayPolicy.requireDc(handshake.dc)
        val target = Target(handshake.dc, handshake.media)
        val expected = generation
        val deadline = now() + SETUP_NS
        val remaining = mutableSetOf(Path.DIRECT, Path.PRIMARY)
        if (backup) remaining += Path.BACKUP
        var last: Exception = ConnectException()
        while (remaining.isNotEmpty()) {
            if (io.closed || Thread.currentThread().isInterrupted) throw EOFException()
            val (state, path, count) = choose(target, expected, remaining) ?: break
            remaining.remove(path)
            val start = now()
            val left = (deadline - start) / NS_PER_MS
            if (left <= 0) throw SocketTimeoutException()
            val budget = if (count > 1) minOf(4_000L, left / 2).coerceAtLeast(1) else left
            val attempt = io.child()
            io.clearSetupFailure()
            try {
                val transport = open(path, attempt, budget.toInt())
                val elapsed = now() - start
                if (generation != expected || io.closed || attempt.closed || elapsed >= budget * NS_PER_MS) {
                    attempt.close()
                    try { transport.close() } catch (_: Exception) {}
                    if (generation != expected) throw EOFException()
                    throw SocketTimeoutException()
                }
                attempt.activateTransfer()
                return Flow(path, transport, handshake.media, elapsed, now,
                    onFailure = { failed(state, path) },
                    onSample = { latency, speed -> measured(state, path, latency, speed) })
            } catch (failure: Exception) {
                attempt.close()
                if (io.closed || Thread.currentThread().isInterrupted) throw failure
                // Local DNS or dial queue pressure says nothing about endpoint health.
                // An IP-based Helper can still be reached within the remaining budget.
                if (path != Path.DIRECT || failure !is RejectedExecutionException) {
                    if (!retryable(failure, attempt.timedOut)) throw failure
                    failed(state, path)
                }
                last = failure
            }
        }
        throw last
    }

    private fun retryable(failure: Exception, timedOut: Boolean) = when (failure) {
        is SSLException -> false
        is HelperRejectedException -> failure.code == EventCode.HELPER_BUSY
        is RegistryException -> failure.code == RegistryFailureCode.NETWORK_UNAVAILABLE ||
            failure.code == RegistryFailureCode.TIMEOUT || (timedOut && failure.code == RegistryFailureCode.CANCELLED)
        is IOException -> true
        else -> false
    }

    class Flow(
        val path: Path,
        val transport: BinaryTransport,
        private val media: Boolean,
        private val setupNs: Long,
        private val now: () -> Long,
        private val onFailure: () -> Unit,
        private val onSample: (Double?, Double?) -> Unit,
    ) {
        @Volatile private var sent: Long? = null
        private var replied = false
        private var bytes = 0
        private var waitingNs = 0L

        fun sentFirstPacket() { sent = now() }
        fun failedFirstReply() { if (!replied) onFailure() }

        /** Only bytes delivered to the local client qualify. Exclude client write
         * stalls, control frames and pauses separating different media requests. */
        fun delivered(size: Int, readStart: Long, readEnd: Long) {
            if (!replied) {
                replied = true
                val latency = setupNs + (sent?.let { (readEnd - it).coerceAtLeast(0) } ?: 0L)
                onSample((latency.toDouble() / NS_PER_MS).coerceIn(1.0, 30_000.0), null)
                return
            }
            if (!media) return
            val wait = readEnd - readStart
            if (wait !in 0L..1_500_000_000L) { bytes = 0; waitingNs = 0; return }
            bytes += size
            waitingNs += wait
            if (bytes >= 256 * 1024) {
                val cost = (waitingNs.toDouble() / NS_PER_MS) * (512 * 1024) / bytes
                onSample(null, cost.coerceIn(1.0, 30_000.0))
                bytes = 0; waitingNs = 0
            }
        }
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val SETUP_NS = 8_000 * NS_PER_MS
        const val RETRY_NS = 30_000 * NS_PER_MS
        const val RESAMPLE_NS = 120_000 * NS_PER_MS
        const val REMEMBER_NS = 600_000 * NS_PER_MS
    }
}

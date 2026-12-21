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
        var confirmedId = 0L
        var failedId = 0L
        var lastInterruption: Long? = null
        var retryAt: Long? = null
        var hardFailure = false
        var latencyMs: Double? = null
        var transferMs: Double? = null

        fun ready(at: Long) = retryAt?.let { at - it >= 0L } == true
        fun available(at: Long) = !hardFailure || ready(at)
        // A cancelled recovery trial can be sampled again without waiting
        // for the periodic two-minute comparison.
        fun trialDue(at: Long): Boolean {
            val retry = retryAt ?: return false
            val last = tried ?: return false
            return at - retry >= 0L && (last - retry < 0L || at - last >= TRIAL_NS)
        }
    }
    private class Scores(val target: Target, var preferred: Path) {
        val samples = Path.entries.associateWith { Sample() }
        var lastComparison: Long? = null
        var nextId = 0L
        var retryAllAt: Long? = null
        var recoveryDelay = FIRST_TRIAL_NS
        var recoveryIndex = 0
    }
    private data class Choice(val state: Scores, val path: Path, val count: Int, val id: Long)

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
    @Synchronized private fun choose(target: Target, expected: Long, remaining: Set<Path>): Choice? {
        if (generation != expected) throw EOFException()
        val at = now()
        // A DNS or validation refresh invalidates old measurements, not the
        // pending connection. Keep its original deadline and unused paths.
        val state = scores.getOrPut(target) {
            val hint = hints[network to target]?.takeIf { it.expires - at > 0 }
            Scores(target, hint?.path ?: Path.DIRECT)
        }
        val choices = remaining.filter { state.samples.getValue(it).available(at) }
        if (choices.isEmpty()) {
            // Only a new client can test an outage. One reservation per DC and
            // traffic class prevents a burst of simultaneous speculative dials.
            if (remaining.size != if (backup) 3 else 2) return null
            val retry = state.retryAllAt ?: return null
            if (at - retry < 0L) return null
            val path = remaining.elementAt(state.recoveryIndex)
            state.recoveryIndex = (state.recoveryIndex + 1) % remaining.size
            state.retryAllAt = at + SETUP_NS
            state.recoveryDelay = minOf(state.recoveryDelay * 2, RETRY_NS)
            state.samples.getValue(path).tried = at
            return Choice(state, path, 1, ++state.nextId)
        }
        val preferred = state.preferred
        val other = if (preferred == Path.DIRECT) Path.PRIMARY else Path.DIRECT
        val current = state.samples.getValue(preferred)
        val alternative = state.samples.getValue(other)
        val lastOther = alternative.tried
        // A winning comparison may flip the preferred route. Don't immediately
        // resample the old winner just because its last session predates the flip.
        val comparisonDue = state.lastComparison?.let { at - it >= RESAMPLE_NS } ?: true
        // Spread simultaneous cold media requests while neither path is proven.
        // The next real client, not a background probe, tests a recovered route.
        val coldBurst = target.media && current.latencyMs == null && alternative.latencyMs == null &&
            current.retryAt == null && state.nextId % 2L == 1L
        val tryOther = if (alternative.retryAt != null) alternative.trialDue(at)
            else current.retryAt != null || (current.tried != null &&
                (coldBurst || lastOther == null || (comparisonDue && at - lastOther >= RESAMPLE_NS)))
        val reserve = state.samples.getValue(Path.BACKUP)
        val path = when {
            // Keep serving a burst on a working reserve while the two previously
            // failed normal paths are already being retried by other sessions.
            Path.BACKUP in choices && reserve.confirmedId > reserve.failedId &&
                current.hardFailure && alternative.hardFailure &&
                !current.trialDue(at) && !alternative.trialDue(at) -> Path.BACKUP
            other in choices && (tryOther || preferred !in choices) -> other
            preferred in choices -> preferred
            Path.BACKUP in choices -> Path.BACKUP
            else -> return null
        }
        if (path == other && preferred in choices) state.lastComparison = at
        state.samples.getValue(path).tried = at
        return Choice(state, path, choices.size, ++state.nextId)
    }

    @Synchronized private fun failed(choice: Choice, interrupted: Boolean = false) {
        val (state, path, _, id) = choice
        if (scores[state.target] !== state) return
        val sample = state.samples.getValue(path)
        // Sequence numbers also distinguish overlapping streams in the same clock tick.
        if (sample.confirmedId > id || sample.failedId >= id) return
        val at = now()
        if (interrupted) {
            // A single pause can be a seek. Repeated stalls are a preference,
            // not a ban: keep this path usable if the alternative fails.
            if (sample.retryAt != null) return
            val last = sample.lastInterruption
            sample.lastInterruption = at
            if (last == null || at - last > RETRY_NS) return
        }
        sample.failedId = id
        sample.lastInterruption = null
        sample.hardFailure = !interrupted
        sample.retryAt = at + RETRY_NS
        if (state.samples.all { (key, value) -> (key == Path.BACKUP && !backup) || !value.available(at) }) {
            state.retryAllAt = at + state.recoveryDelay + kotlin.random.Random.nextLong(500 * NS_PER_MS)
        }
        sample.latencyMs = null
        sample.transferMs = null
        if (path == state.preferred) {
            state.preferred = if (path == Path.DIRECT) Path.PRIMARY else Path.DIRECT
            hints.remove(network to state.target)
        }
    }

    @Synchronized private fun measured(choice: Choice, latency: Double?, transfer: Double?) {
        val (state, path, _, id) = choice
        if (scores[state.target] !== state) return
        val sample = state.samples.getValue(path)
        val at = now()
        if (id <= sample.failedId) return
        if (latency != null) {
            if (id < sample.confirmedId) return
            sample.confirmedId = id
            state.retryAllAt = null
            state.recoveryDelay = FIRST_TRIAL_NS
            state.recoveryIndex = 0
            sample.hardFailure = false
            sample.retryAt = null
        }
        if (path == Path.BACKUP || sample.retryAt != null) return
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
            val choice = choose(target, expected, remaining) ?: break
            val (_, path, count) = choice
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
                    onFailure = { interrupted -> failed(choice, interrupted) },
                    onSample = { latency, speed -> measured(choice, latency, speed) })
            } catch (failure: Exception) {
                attempt.close()
                if (io.closed || Thread.currentThread().isInterrupted) throw failure
                // Local DNS or dial queue pressure says nothing about endpoint health.
                // An IP-based Helper can still be reached within the remaining budget.
                if (path != Path.DIRECT || failure !is RejectedExecutionException) {
                    if (!retryable(failure, attempt.timedOut)) throw failure
                    failed(choice)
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
        private val onFailure: (Boolean) -> Unit,
        private val onSample: (Double?, Double?) -> Unit,
    ) {
        @Volatile private var sent: Long? = null
        @Volatile private var requests = 0L
        private var deliveredRequests = 0L
        private var replied = false
        private var bytes = 0
        private var waitingNs = 0L
        private var lastRead = 0L
        private var activeBurst = false

        fun sentFirstPacket() { sent = now() }
        // Only the upload thread writes this counter.
        fun sentRequest() { requests++ }
        fun failedFirstReply() { if (!replied) onFailure(false) }

        fun upstreamInterrupted(frameTimedOut: Boolean) {
            if (activeBurst && (frameTimedOut || now() - lastRead in 0L..MAX_STALL_NS)) onFailure(true)
        }

        private fun resetBurst() {
            bytes = 0
            waitingNs = 0L
            activeBurst = false
        }

        /** Only bytes delivered to the local client qualify. Exclude client write
         * stalls, control frames and pauses separating different media requests. */
        fun delivered(size: Int, readStart: Long, readEnd: Long) {
            val current = requests
            val nextRequest = current != deliveredRequests
            deliveredRequests = current
            if (!replied) {
                replied = true
                lastRead = readEnd
                val latency = setupNs + (sent?.let { (readEnd - it).coerceAtLeast(0) } ?: 0L)
                onSample((latency.toDouble() / NS_PER_MS).coerceIn(1.0, 30_000.0), null)
                return
            }
            if (!media) return
            val blockedWriter = readStart - lastRead > GAP_NS
            lastRead = readEnd
            // The first read after a blocked client can drain an already buffered
            // TLS record. It is not a measurement of current network throughput.
            if (blockedWriter) {
                resetBurst()
                return
            }
            val wait = readEnd - readStart
            if (wait !in 0L..GAP_NS) {
                if (!nextRequest && activeBurst && wait in GAP_NS..MAX_STALL_NS) onFailure(true)
                resetBurst()
                return
            }
            bytes += size
            waitingNs += wait
            if (bytes >= 128 * 1024) {
                activeBurst = true
                val cost = (waitingNs.toDouble() / NS_PER_MS) * (512 * 1024) / bytes
                onSample(null, cost.coerceIn(1.0, 30_000.0))
                bytes = 0; waitingNs = 0
            }
        }
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val SETUP_NS = 8_000 * NS_PER_MS
        const val FIRST_TRIAL_NS = 2_000 * NS_PER_MS
        const val RETRY_NS = 30_000 * NS_PER_MS
        const val TRIAL_NS = 5_000 * NS_PER_MS
        const val GAP_NS = 1_500 * NS_PER_MS
        const val MAX_STALL_NS = 10_000 * NS_PER_MS
        const val RESAMPLE_NS = 120_000 * NS_PER_MS
        const val REMEMBER_NS = 600_000 * NS_PER_MS
    }
}

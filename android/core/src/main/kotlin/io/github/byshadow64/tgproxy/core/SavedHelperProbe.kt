package io.github.byshadow64.tgproxy.core

import java.io.EOFException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Fixed diagnostics only. Never expose a socket address, credentials or a transport exception. */
class SavedHelperProbeException(val code: EventCode) : Exception(code.name)

/** User-initiated admission check. The Helper opens one Telegram WebSocket before replying OK. */
object SavedHelperProbe {
    private const val CHAT_DC = 2
    private const val PROBE_TIMEOUT_SECONDS = 8L

    /**
     * Blocks through lease, pinned TLS and Helper admission, then closes without an MTProto frame.
     * [cancelled] must be safe to poll from the deadline thread. Registry failures and cancellation
     * use [RegistryException]. Other failures use [SavedHelperProbeException].
     */
    fun verify(provider: HelperConnectionProvider, configured: HelperSettings, cancelled: () -> Boolean) =
        verify(provider, configured, System::nanoTime, cancelled)

    internal fun verify(provider: HelperConnectionProvider, configured: HelperSettings,
                        nanoTime: () -> Long, cancelled: () -> Boolean) =
        probe(provider, configured, nanoTime, cancelled, telegram = false)

    /**
     * Checks admission and one anonymous req_pq_multi/resPQ exchange through the same Helper.
     * The nonce identifies this request. It does not authenticate Telegram independently of the Helper.
     * Cancellation and failures use the same exceptions as [verify].
     */
    fun verifyTelegram(provider: HelperConnectionProvider, configured: HelperSettings, cancelled: () -> Boolean) =
        verifyTelegram(provider, configured, System::nanoTime, cancelled)

    internal fun verifyTelegram(provider: HelperConnectionProvider, configured: HelperSettings,
                                nanoTime: () -> Long, cancelled: () -> Boolean) =
        probe(provider, configured, nanoTime, cancelled, telegram = true)

    private fun probe(provider: HelperConnectionProvider, configured: HelperSettings,
                      nanoTime: () -> Long, cancelled: () -> Boolean, telegram: Boolean) {
        val owner = Thread.currentThread()
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_TIMEOUT_SECONDS)
        fun deadlineReached() = deadline - nanoTime() <= 0
        fun stopped() = owner.isInterrupted || cancelled()
        fun checkActive() {
            if (stopped()) throw RegistryException(RegistryFailureCode.CANCELLED)
            if (deadlineReached()) throw SavedHelperProbeException(EventCode.TIMEOUT)
        }
        checkActive()
        // A lease can return concurrently with Stop, before the next deadline tick.
        val guarded = object : HelperConnectionProvider {
            override fun settings(cancelled: () -> Boolean) =
                provider.settings { cancelled() || stopped() || deadlineReached() }.also { checkActive() }

            override fun refreshRejected(used: HelperSettings, expired: Boolean, cancelled: () -> Boolean) =
                provider.refreshRejected(used, expired) { cancelled() || stopped() || deadlineReached() }
                    .also { checkActive() }
        }
        SessionIo(nanoTime = nanoTime).use { io ->
            // A silent Helper can stall even before the first byte of a frame. Keep the
            // initial deadline active across the lease, TLS, admission and the full reply.
            val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "tgproxy-helper-probe").apply { isDaemon = true }
            }
            try {
                watchdog.scheduleAtFixedRate({
                    if (stopped() || deadlineReached()) io.close() else io.expire(nanoTime())
                }, 0, 50, TimeUnit.MILLISECONDS)
                val domain = TelegramRelayPolicy.officialDomain(CHAT_DC, media = false)
                HelperTransport.open(configured, guarded, domain, io).use { helper ->
                    checkActive()
                    if (telegram) exchange(helper, ::checkActive)
                    checkActive()
                }
            } catch (failure: Exception) {
                if (failure is InterruptedException) owner.interrupt()
                checkActive()
                if (io.timedOut) throw SavedHelperProbeException(EventCode.TIMEOUT)
                if (failure is RegistryException) throw failure
                throw SavedHelperProbeException(when (failure) {
                    is HelperRejectedException -> failure.code
                    is PinMismatchException -> EventCode.HELPER_PIN_MISMATCH
                    is SocketTimeoutException -> EventCode.TIMEOUT
                    is ProtocolException -> EventCode.PROTOCOL_ERROR
                    is IllegalArgumentException -> EventCode.HELPER_INVALID_SETTINGS
                    else -> EventCode.UPSTREAM_UNAVAILABLE
                })
            } finally {
                watchdog.shutdownNow()
            }
        }
    }

    private const val RES_PQ = 0x05162463
    private const val VECTOR = 0x1cb5c415
    internal const val MAX_REPLY_BYTES = 4096

    private fun exchange(helper: HelperTransport, checkActive: () -> Unit) {
        val init = Obfuscated2.relayInit(CHAT_DC, TransportProtocol.PADDED_INTERMEDIATE)
        val up = StreamCipher(init.copyOfRange(8, 40), init.copyOfRange(40, 56)).also { it.skipInit() }
        val reverse = init.copyOfRange(8, 56).reversedArray()
        val down = StreamCipher(reverse.copyOfRange(0, 32), reverse.copyOfRange(32, 48))
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
        checkActive()
        helper.send(init)
        checkActive()
        helper.send(up.update(request(nonce)))

        // Helper frames and TLS reads need not align with the MTProto length prefix or body.
        val reply = ByteBuffer.allocate(4 + MAX_REPLY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        var expectedBytes = reply.capacity()
        while (reply.position() < expectedBytes) {
            checkActive()
            val chunk = helper.receive() ?: throw EOFException()
            if (chunk.isEmpty() || chunk.size > expectedBytes - reply.position()) throw ProtocolException()
            val readingLength = reply.position() < 4
            reply.put(down.update(chunk))
            if (readingLength && reply.position() >= 4) {
                val size = reply.getInt(0)
                if (size !in 68..MAX_REPLY_BYTES || reply.position() > 4 + size) throw ProtocolException()
                expectedBytes = 4 + size
            }
        }
        validateResponse(ByteBuffer.wrap(reply.array(), 4, expectedBytes - 4).order(ByteOrder.LITTLE_ENDIAN), nonce)
    }

    internal fun request(nonce: ByteArray): ByteArray {
        val now = System.currentTimeMillis()
        val messageId = ((now / 1000) shl 32) or ((((now % 1000) shl 32) / 1000) and -4L)
        // Padded intermediate framing, auth_key_id = 0, unencrypted MTProto message.
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(40).putLong(0L).putLong(messageId).putInt(20).putInt(0xbe7e8ef1.toInt()).put(nonce).array()
    }

    internal fun validateResponse(reply: ByteBuffer, nonce: ByteArray) {
        if (reply.long != 0L || (reply.long and 1L) == 0L) throw ProtocolException()
        val bodySize = reply.int
        if (bodySize !in 48..reply.remaining() || bodySize % 4 != 0 || reply.remaining() - bodySize > 15)
            throw ProtocolException()
        val body = ByteBuffer.wrap(reply.array(), reply.position(), bodySize).order(ByteOrder.LITTLE_ENDIAN)
        if (body.int != RES_PQ || !MessageDigest.isEqual(nonce, ByteArray(16).also { body.get(it) }))
            throw ProtocolException()
        // resPQ also contains a server nonce, a TL string (pq) and a vector of 64-bit fingerprints.
        body.get(ByteArray(16))
        val pqLength = body.get().toInt() and 255
        val padding = 3 - (pqLength % 4)
        if (pqLength !in 1..8 || body.remaining() < pqLength + padding + 8) throw ProtocolException()
        body.get(ByteArray(pqLength))
        repeat(padding) { if (body.get() != 0.toByte()) throw ProtocolException() }
        if (body.int != VECTOR) throw ProtocolException()
        val count = body.int
        if (body.remaining() % 8 != 0 || count != body.remaining() / 8) throw ProtocolException()
    }
}

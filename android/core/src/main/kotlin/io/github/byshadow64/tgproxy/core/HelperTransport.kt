package io.github.byshadow64.tgproxy.core

import java.io.EOFException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

internal class HelperTransport private constructor(private val socket: Socket, private val io: SessionIo) : BinaryTransport {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val sendLock = Any()
    private var remaining = 0
    private var frameSize = 0
    override fun substantiveReply(chunk: ByteArray) = frameSize - remaining > QUICK_ACK_BYTES
    override val incompleteFrame get() = remaining > 0

    override fun send(bytes: ByteArray) = synchronized(sendLock) {
        if (bytes.size > MAX_FRAME_BYTES) throw ProtocolException()
        val header = byteArrayOf(
            (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte(),
        )
        io.sendFrame(output, header, bytes)
    }

    override fun receive(): ByteArray? = try {
        if (remaining == 0) {
            val first = input.read() // No traffic is not a failed helper session.
            if (first < 0) throw EOFException()
            remaining = io.operation("helper-frame", READ_TIMEOUT_MS) {
                val rest = input.exactly(3)
                val length = (first.toLong() shl 24) or ((rest[0].toLong() and 255) shl 16) or ((rest[1].toLong() and 255) shl 8) or (rest[2].toLong() and 255)
                if (length > MAX_FRAME_BYTES) throw ProtocolException()
                length.toInt().also { frameSize = it }
            }
        }
        io.operation("helper-frame", READ_TIMEOUT_MS) {
            val count = minOf(remaining, STREAM_CHUNK_BYTES)
            input.readChunk(count).also { remaining -= it.size }
        }
    } catch (_: EOFException) { null }

    override fun close() { io.close(); try { socket.close() } catch (_: Exception) {} }

    companion object {
        private const val SETUP_TIMEOUT_MS = 8_000

        /** One setup budget and at most one retry, before the engine publishes or writes the relay. */
        fun open(configured: HelperSettings, provider: HelperConnectionProvider?, domain: String, io: SessionIo,
                 budgetMillis: Int = SETUP_TIMEOUT_MS, onBusyRetry: () -> Unit = {}): HelperTransport =
            io.operation("helper-setup", minOf(budgetMillis, SETUP_TIMEOUT_MS)) {
                TelegramRelayPolicy.requireHelperDomain(domain)
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(minOf(budgetMillis, SETUP_TIMEOUT_MS).toLong())
                val owner = Thread.currentThread()
                val cancelled = { io.closed || owner.isInterrupted }
                fun checkReady() {
                    if (cancelled()) throw EOFException()
                    if (deadline - System.nanoTime() <= 0) throw SocketTimeoutException()
                }
                fun attempt(settings: HelperSettings): HelperTransport {
                    checkReady()
                    // Signed renewals may rotate the pin and port, never the configured server IP.
                    if (settings.host != configured.host || settings.port !in 1..65535 ||
                        settings.token.toByteArray(Charsets.UTF_8).size !in 32..512)
                        throw HelperRejectedException(EventCode.HELPER_INVALID_SETTINGS)
                    val connected = connect(settings, domain, io)
                    try { checkReady() }
                    catch (failure: Exception) { io.abort(connected.socket); throw failure }
                    return connected
                }

                val first = if (provider == null) configured else io.operation("helper-lease", minOf(budgetMillis, SETUP_TIMEOUT_MS)) {
                    provider.settings(cancelled)
                }
                try {
                    attempt(first)
                } catch (failure: HelperRejectedException) {
                    if (provider == null) throw failure
                    checkReady()
                    val retry = when (failure.code) {
                        EventCode.HELPER_BUSY -> {
                            // connect() has already retired the socket. Wait for a slot with the same credentials.
                            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(250, 501))
                            if (deadline - until <= 0) throw failure
                            onBusyRetry()
                            while (true) {
                                checkReady()
                                val left = until - System.nanoTime()
                                if (left <= 0) break
                                TimeUnit.NANOSECONDS.sleep(minOf(left, 25_000_000L))
                            }
                            first
                        }
                        EventCode.HELPER_LEASE_EXPIRED, EventCode.HELPER_REJECTED -> {
                            val replacement = io.operation("helper-lease", minOf(budgetMillis, SETUP_TIMEOUT_MS)) {
                                provider.refreshRejected(first, failure.code == EventCode.HELPER_LEASE_EXPIRED, cancelled)
                            }
                            replacement?.takeIf { it.token != first.token } ?: throw failure
                        }
                        else -> throw failure
                    }
                    io.clearSetupFailure()
                    attempt(retry)
                }
            }

        fun fingerprint(hex: String): ByteArray {
            val value = hex.replace(":", "").replace(" ", "").lowercase()
            require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' })
            return ByteArray(32) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        fun connect(settings: HelperSettings, domain: String, io: SessionIo): HelperTransport {
            TelegramRelayPolicy.requireHelperDomain(domain)
            val expected = fingerprint(settings.fingerprintHex)
            val manager = PinnedTrustManager(expected)
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
            val socket: SSLSocket
            try { socket = tlsConnect(settings.host, settings.port, io, null, context.socketFactory) }
            catch (failure: Exception) {
                if (manager.mismatch.get()) throw PinMismatchException()
                throw failure
            }
            // A second explicit check makes the authentication-before-credentials invariant visible.
            val actual = MessageDigest.getInstance("SHA-256").digest(socket.session.peerCertificates[0].encoded)
            if (!MessageDigest.isEqual(expected, actual)) { socket.close(); throw PinMismatchException() }
            val transport = HelperTransport(socket, io)
            try {
                transport.send(settings.token.toByteArray(Charsets.UTF_8))
                transport.send(domain.toByteArray(Charsets.US_ASCII))
                io.operation("helper-auth", HANDSHAKE_TIMEOUT_MS, socket) {
                    socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                    try {
                        val response = transport.input.exactly(readLength(transport.input, 2))
                        when (response.toString(Charsets.US_ASCII)) {
                            "OK" -> Unit
                            "NO" -> throw HelperRejectedException(EventCode.HELPER_REJECTED)
                            "BZ" -> throw HelperRejectedException(EventCode.HELPER_BUSY)
                            "EX" -> throw HelperRejectedException(EventCode.HELPER_LEASE_EXPIRED)
                            "RT" -> throw HelperRejectedException(EventCode.HELPER_ROUTE_REJECTED)
                            else -> throw ProtocolException()
                        }
                    } finally { socket.soTimeout = 0 }
                }
                return transport
            } catch (failure: Exception) {
                // The engine reports authentication failures before retiring the
                // client session. Closing the entire SessionIo here masks rejection.
                io.abort(socket)
                throw failure
            }
        }
    }
}

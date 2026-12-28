package io.github.byshadow64.tgproxy.core

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One anonymous Telegram request through the running listener. No account or file is used. */
object LocalConnectionCheck {
    enum class Result { REPLY, LOCAL_UNAVAILABLE, HELPER_CONNECT, HELPER_TLS, HELPER_ACCESS, NO_REPLY, CANCELLED }

    // Match only the two ends of the same loopback socket. Concurrent Telegram
    // sessions and the other probe cannot supply a failure for this check.
    private data class Ports(val listener: Int, val client: Int)
    private class Probe { @Volatile var session: SessionIo? = null }
    private val pending = ConcurrentHashMap<Ports, Probe>()

    internal fun helperSetup(client: Socket, session: SessionIo) {
        if (pending.isNotEmpty()) pending.remove(Ports(client.localPort, client.port))?.session = session
    }

    fun check(port: Int, secretHex: String, media: Boolean, cancelled: () -> Boolean): Result =
        check(port, secretHex, media, 10_000, cancelled)

    internal fun check(port: Int, secretHex: String, media: Boolean, timeoutMs: Int, cancelled: () -> Boolean): Result {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val probe = Probe()
        var ports: Ports? = null
        fun remaining(): Int {
            val nanos = deadline - System.nanoTime()
            if (nanos <= 0 || cancelled()) throw SocketTimeoutException()
            return TimeUnit.NANOSECONDS.toMillis(nanos).coerceIn(1, 250).toInt()
        }
        return try {
            val secret = Obfuscated2.secret(secretHex)
            try {
                Socket().use { socket ->
                    val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                    socket.connect(InetSocketAddress(address, port), remaining())
                    // Register before writing the header. The listener claims the
                    // entry only after validating it, before dialing the Helper.
                    ports = Ports(port, socket.localPort).also { pending[it] = probe }
                    val init = Obfuscated2.localProbeInit(media, secret)
                    fun cipher(key: ByteArray): StreamCipher {
                        val digest = MessageDigest.getInstance("SHA-256")
                        digest.update(key, 0, 32)
                        return StreamCipher(digest.digest(secret), key.copyOfRange(32, 48))
                    }
                    val key = init.copyOfRange(8, 56)
                    val send = cipher(key).also { it.skipInit() }
                    val receive = cipher(key.reversedArray())
                    val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
                    remaining()
                    socket.getOutputStream().write(init + send.update(SavedHelperProbe.request(nonce)))
                    val input = socket.getInputStream()
                    fun read(size: Int): ByteBuffer {
                        val bytes = ByteArray(size)
                        var offset = 0
                        while (offset < size) {
                            socket.soTimeout = remaining()
                            val n = try { input.read(bytes, offset, size - offset) }
                            catch (_: SocketTimeoutException) { continue }
                            if (n <= 0) throw java.io.EOFException()
                            offset += n
                        }
                        return ByteBuffer.wrap(receive.update(bytes)).order(ByteOrder.LITTLE_ENDIAN)
                    }
                    val length = read(4).int
                    if (length !in 68..SavedHelperProbe.MAX_REPLY_BYTES) return Result.NO_REPLY
                    SavedHelperProbe.validateResponse(read(length), nonce)
                    remaining()
                    Result.REPLY
                }
            } finally { secret.fill(0) }
        } catch (_: Exception) {
            when {
                cancelled() -> Result.CANCELLED
                ports == null -> Result.LOCAL_UNAVAILABLE
                else -> when (probe.session?.failureStage) {
                    EngineStage.CONNECT, EngineStage.DNS -> Result.HELPER_CONNECT
                    EngineStage.TLS -> Result.HELPER_TLS
                    EngineStage.HELPER_LEASE, EngineStage.HELPER_AUTH -> Result.HELPER_ACCESS
                    else -> Result.NO_REPLY
                }
            }
        } finally {
            ports?.let { pending.remove(it, probe) }
        }
    }
}

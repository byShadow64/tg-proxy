package io.github.byshadow64.tgproxy.core

import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val MAX_FRAME_BYTES = 16 * 1024 * 1024
internal const val STREAM_CHUNK_BYTES = 64 * 1024
internal const val CONNECT_TIMEOUT_MS = 10_000
internal const val HANDSHAKE_TIMEOUT_MS = 15_000
internal const val READ_TIMEOUT_MS = 120_000
internal const val WRITE_TIMEOUT_MS = 30_000
internal const val IDLE_WATCHDOG_MS = 5_000L
internal const val TLS_CHUNK_BYTES = 16 * 1024
internal const val QUICK_ACK_BYTES = 4

internal class ProtocolException : Exception()
internal class PinMismatchException : Exception()
internal class HelperRejectedException(val code: EventCode) : Exception()

internal interface BinaryTransport : Closeable {
    fun send(bytes: ByteArray)
    fun receive(): ByteArray?
    // Called on the receive thread immediately after a non-empty read.
    fun substantiveReply(chunk: ByteArray): Boolean = chunk.size > QUICK_ACK_BYTES
    // EOF between complete frames can be a normal end of stream.
    val incompleteFrame: Boolean get() = false
    val proactivePing: Boolean get() = false
    // Unknown ping schedules must retain the fast watchdog.
    fun keepAliveDelayNanos(nowNanos: Long): Long = if (proactivePing) 0L else Long.MAX_VALUE
    fun claimKeepAlive(nowNanos: Long): Boolean = false
    fun keepAlive() {}
}

/** Each blocking operation has a deadline. The engine watchdog closes sockets on expiry. */
internal class SessionIo(
    private val parent: SessionIo? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onShortDeadline: (() -> Unit)? = parent?.onShortDeadline,
) : Closeable {
    private class Deadline(val until: Long, val abortSocket: Socket?, val fired: AtomicBoolean = AtomicBoolean())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val rawSockets = ConcurrentHashMap<Socket, Socket>()
    private val deadlines = ConcurrentHashMap<String, Deadline>()
    private val children = ConcurrentHashMap.newKeySet<SessionIo>()
    @Volatile private var activeTransfer = false
    @Volatile var closed = false; private set
    @Volatile var timedOut = false; private set
    @Volatile var failureStage: EngineStage? = null; private set
    fun clearSetupFailure() { failureStage = null }
    private fun failure(stage: EngineStage?) { failureStage = stage; parent?.failure(stage) }
    private fun timeout(stage: EngineStage?) { timedOut = true; failure(stage); if (activeTransfer) parent?.timeout(stage) }
    fun activateTransfer() { activeTransfer = true }

    /** A local port probe can connect without ever sending an MTProto header. */
    fun readClientInit(client: Socket, input: InputStream): ByteArray? {
        val header = ByteArray(64)
        var received = 0
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TIMEOUT_MS.toLong())
        try {
            // Abort only this socket so the reader can distinguish an empty probe
            // from a stalled header. finish() must not emit a second timeout.
            operation("client-init", HANDSHAKE_TIMEOUT_MS, client) {
                while (received < header.size) {
                    val remaining = deadline - nanoTime()
                    if (remaining <= 0) throw SocketTimeoutException()
                    // A trickle of bytes cannot renew the original read budget.
                    client.soTimeout = (TimeUnit.NANOSECONDS.toMillis(remaining - 1) + 1).toInt()
                    val count = input.read(header, received, header.size - received)
                    if (count < 0) break
                    received += count
                    if (deadline - nanoTime() <= 0) throw SocketTimeoutException()
                }
            }
        } catch (timeout: SocketTimeoutException) {
            if (received > 0) throw timeout
        } catch (_: EOFException) {
            // Handle a truncated header just like read() returning -1.
        } catch (_: SocketException) {
            // A local reset before setup says nothing about upstream availability.
        }
        return when {
            closed || received == 0 -> null
            received == header.size -> header
            else -> header.copyOf(received) // Obfuscated2 rejects an incomplete header before decryption.
        }
    }

    @Synchronized fun child(): SessionIo {
        if (closed) throw EOFException()
        return SessionIo(this, nanoTime).also(children::add)
    }

    fun expectFirstReply() {
        if (!closed && deadlines.putIfAbsent("first-reply", Deadline(nanoTime() + TimeUnit.SECONDS.toNanos(20), null)) == null)
            onShortDeadline?.invoke()
    }
    fun receivedFirstReply() { deadlines.remove("first-reply") }

    // A continuation can span several receive calls and interleaved control frames.
    fun expectContinuation(nowNanos: Long) {
        if (!closed) deadlines["ws-continuation"] = Deadline(nowNanos + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MS.toLong()), null)
    }
    fun receivedContinuation() { deadlines.remove("ws-continuation") }

    @Synchronized fun track(socket: Socket, raw: Socket? = null): Socket {
        if (closed) { socket.close(); throw EOFException() }
        sockets.add(socket)
        if (raw != null) rawSockets[socket] = raw
        return socket
    }
    fun <T> operation(name: String, timeoutMs: Int, abortSocket: Socket? = null, action: () -> T): T {
        if (closed) throw EOFException()
        val deadline = Deadline(nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()), abortSocket)
        deadlines[name] = deadline
        try {
            // Transfers have at least 20 s to the next deadline. A shorter operation
            // must also wake an idle watchdog, including operations on child routes.
            if (timeoutMs <= 2 * IDLE_WATCHDOG_MS) onShortDeadline?.invoke()
            val result = action()
            // A native call can still return normally after the watchdog has
            // retired this individual socket. Only the owner of the deadline
            // can publish a successful attempt, even before abort() completes.
            if (abortSocket != null) {
                if (!deadlines.remove(name, deadline)) {
                    if (closed && !deadline.fired.get()) throw EOFException()
                    throw SocketTimeoutException()
                }
                // A completed native call can beat the next watchdog tick but
                // still miss its deadline. Leave the other routes usable.
                if (deadline.until - nanoTime() <= 0) {
                    abort(abortSocket)
                    throw SocketTimeoutException()
                }
            }
            return result
        }
        catch (failure: Exception) {
            // The outer Helper budget includes lease, DNS, TCP, TLS and authentication.
            if (!closed && (name != "helper-setup" || failureStage == null)) failure(stage(name))
            if (deadline.fired.get()) throw java.net.SocketTimeoutException()
            throw failure
        }
        finally { deadlines.remove(name, deadline) }
    }
    fun hasDeadline(): Boolean = deadlines.isNotEmpty() || children.any { it.hasDeadline() }

    fun expire(now: Long) {
        if (children.isNotEmpty()) children.forEach { it.expire(now) }
        if (deadlines.isEmpty()) return
        val expired = deadlines.entries.filter { now >= it.value.until }.minByOrNull { it.value.until }
        // A read may have completed or renewed this deadline since the scan.
        if (!closed && expired != null && deadlines.remove(expired.key, expired.value)) {
            expired.value.fired.set(true)
            val current = if (expired.key == "helper-setup")
                deadlines.keys.firstNotNullOfOrNull { stage(it) } ?: stage(expired.key)
            else stage(expired.key)
            failure(current)
            if (expired.value.abortSocket != null) abort(expired.value.abortSocket!!)
            else { timeout(current); close() }
        }
    }
    fun abort(socket: Socket) {
        val raw = rawSockets.remove(socket)
        if (raw != null) { try { raw.close() } catch (_: Exception) {}; sockets.remove(raw) }
        try { socket.close() } catch (_: Exception) {}
        sockets.remove(socket)
    }
    @Synchronized override fun close() {
        closed = true
        children.toList().forEach { it.close() }; children.clear()
        // Abort the raw descriptors first: TLS close_notify must never wait behind a blocked TLS write.
        val copy = sockets.toList()
        copy.filterNot { it is javax.net.ssl.SSLSocket }.forEach { try { it.close() } catch (_: Exception) {} }
        copy.filterIsInstance<javax.net.ssl.SSLSocket>().forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear(); rawSockets.clear(); deadlines.clear()
        parent?.children?.remove(this)
    }

    private fun stage(name: String): EngineStage? = when (name) {
        "client-init" -> EngineStage.CLIENT_HANDSHAKE
        "dns" -> EngineStage.DNS
        "connect" -> EngineStage.CONNECT
        "route-setup" -> EngineStage.CONNECT
        "tls" -> EngineStage.TLS
        "ws-upgrade" -> EngineStage.WEBSOCKET_HANDSHAKE
        "helper-auth" -> EngineStage.HELPER_AUTH
        "helper-setup" -> EngineStage.HELPER_SETUP
        "helper-lease" -> EngineStage.HELPER_LEASE
        "first-reply" -> EngineStage.FIRST_REPLY
        "ws-frame", "ws-continuation", "helper-frame" -> EngineStage.FRAME_PROGRESS
        "client-write", "helper-write", "ws-write" -> EngineStage.WRITE
        else -> null
    }
}

/** Caller holds its send lock. Split blocking writes, never the wire frame. */
internal fun SessionIo.sendFrame(
    output: OutputStream, header: ByteArray, payload: ByteArray, mask: ByteArray? = null,
) {
    val stage = if (mask == null) "helper-write" else "ws-write"
    val scratch = if (mask == null) null else ByteArray(minOf(TLS_CHUNK_BYTES, payload.size))
    var offset = 0
    do {
        // A slow frame can span many TLS records. Renew only after output.write returns.
        operation(stage, WRITE_TIMEOUT_MS) {
            if (offset == 0) output.write(header)
            val count = minOf(TLS_CHUNK_BYTES, payload.size - offset)
            if (scratch != null && mask != null) {
                for (i in 0 until count) {
                    scratch[i] = (payload[offset + i].toInt() xor mask[(offset + i) and 3].toInt()).toByte()
                }
                output.write(scratch, 0, count)
            } else {
                output.write(payload, offset, count)
            }
            offset += count
            if (offset == payload.size) output.flush()
        }
    } while (offset < payload.size)
}

internal fun InputStream.exactly(size: Int): ByteArray {
    if (size < 0 || size > MAX_FRAME_BYTES) throw ProtocolException()
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val read = read(bytes, offset, size - offset)
        if (read < 0) throw EOFException()
        if (read == 0) continue
        offset += read
    }
    return bytes
}

/** Binary transports are streams: forward bytes already received without filling a 64 KiB batch. */
internal fun InputStream.readChunk(limit: Int): ByteArray {
    if (limit < 0 || limit > STREAM_CHUNK_BYTES) throw ProtocolException()
    if (limit == 0) return ByteArray(0)
    // Both Helper and WSS read from TLS. Allocate for one plaintext record
    // instead of discarding most of a 64 KiB array on every partial read.
    val bytes = ByteArray(minOf(limit, TLS_CHUNK_BYTES))
    while (true) {
        val count = read(bytes)
        if (count < 0) throw EOFException()
        if (count > 0) return if (count == bytes.size) bytes else bytes.copyOf(count)
    }
}

internal fun readLength(input: InputStream, limit: Int = MAX_FRAME_BYTES): Int {
    val bytes = input.exactly(4)
    val value = bytes.fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 255) }
    if (value > limit) throw ProtocolException()
    return value.toInt()
}

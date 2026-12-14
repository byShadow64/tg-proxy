package io.github.byshadow64.tgproxy.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class UploadProgressTest {
    // Simulate the blocking socket below both frame writers, after authentication.
    private class SlowSocket(val stall: Boolean = false) : Socket() {
        var now = 0L
        val io = SessionIo(nanoTime = { now })
        val wire = ByteArrayOutputStream()
        var flushes = 0
        private val sink = object : OutputStream() {
            override fun write(b: Int) = wire.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len > 14) {
                    // A 128 KiB upload takes 64 seconds. No individual TLS record stalls.
                    now += TimeUnit.SECONDS.toNanos(64) * len / (128 * 1024)
                    if (stall && wire.size() > 14) now += TimeUnit.SECONDS.toNanos(30)
                    io.expire(now)
                    if (io.closed) throw SocketTimeoutException()
                }
                wire.write(b, off, len)
            }
            override fun flush() { flushes++ }
        }
        override fun getOutputStream(): OutputStream = sink
        override fun getInputStream(): InputStream = byteArrayOf().inputStream()

        fun transport(webSocket: Boolean): BinaryTransport = if (webSocket) {
            WebSocketTransport::class.java.declaredConstructors.single { it.parameterCount == 5 }
                .apply { isAccessible = true }.newInstance(this, inputStream, io, { now }, false) as BinaryTransport
        } else {
            HelperTransport::class.java.getDeclaredConstructor(Socket::class.java, SessionIo::class.java)
                .apply { isAccessible = true }.newInstance(this, io)
        }
    }

    @Test fun slowHelperUpload() = checkUpload(webSocket = false)
    @Test fun slowWebSocketUpload() = checkUpload(webSocket = true)

    private fun checkUpload(webSocket: Boolean) {
        val bytes = ByteArray(128 * 1024 + 7) { it.toByte() }
        SlowSocket().use { socket ->
            socket.transport(webSocket).use { transport ->
                transport.send(bytes)
                socket.io.expire(Long.MAX_VALUE)
                assertFalse(socket.io.closed)
                assertEquals(1, socket.flushes)
                val frame = ByteBuffer.wrap(socket.wire.toByteArray())
                if (webSocket) {
                    assertEquals(0x82, frame.get().toInt() and 255)
                    assertEquals(0xff, frame.get().toInt() and 255)
                    assertEquals(bytes.size.toLong(), frame.long)
                    val mask = ByteArray(4).also { frame.get(it) }
                    assertArrayEquals(bytes, ByteArray(frame.remaining()) { (frame.get().toInt() xor mask[it and 3].toInt()).toByte() })
                } else {
                    assertEquals(bytes.size, frame.int)
                    assertArrayEquals(bytes, ByteArray(frame.remaining()).also { frame.get(it) })
                }
            }
        }
        SlowSocket(stall = true).use { socket ->
            socket.transport(webSocket).use { transport ->
                assertThrows(SocketTimeoutException::class.java) { transport.send(bytes) }
                assertTrue(socket.io.timedOut)
                assertEquals(EngineStage.WRITE, socket.io.failureStage)
                assertEquals(0, socket.flushes)
            }
        }
    }
}

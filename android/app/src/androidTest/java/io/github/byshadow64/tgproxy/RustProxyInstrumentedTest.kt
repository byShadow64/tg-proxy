package io.github.byshadow64.tgproxy

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetSocketAddress
import java.net.Socket
import java.net.ConnectException
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RustProxyInstrumentedTest {
    private external fun nativeStart(secretHigh: Long, secretLow: Long): Int
    private external fun nativeStop(): Int
    private external fun nativeSnapshot(counters: LongArray): Int
    private val counters = LongArray(10)

    @Test fun loopbackListenerRejectsIncompleteHandshakeAndClosesActiveSockets() {
        assumeTrue("Explicit Rust probe only", InstrumentationRegistry.getArguments().getString("rustProxyProbe") == "1")
        System.loadLibrary("tgproxy_android")
        val random = SecureRandom()
        val high = random.nextLong()
        val low = random.nextLong()
        val port = nativeStart(high, low)
        assertTrue("Rust listener failed to bind loopback", port in 1..65535)
        try {
            assertEquals(-2, nativeStart(high, low))
            val tooShort = LongArray(8) { -42L }
            assertEquals(-1, nativeSnapshot(tooShort))
            assertTrue(tooShort.all { it == -42L })
            assertEquals(0, nativeSnapshot(counters))
            assertTrue(counters.all { it == 0L })
            val address = InetSocketAddress("127.0.0.1", port)
            Socket().use { socket ->
                socket.connect(address, 2_000)
                socket.soTimeout = 2_000
                awaitActive(1)
                assertEquals(1L, counters[1])
                socket.getOutputStream().write(ByteArray(63))
                socket.shutdownOutput()
                assertEquals(-1, socket.getInputStream().read())
                awaitActive(0)
            }
            Socket().use { socket ->
                socket.connect(address, 2_000)
                socket.soTimeout = 2_000
                awaitActive(1)
                assertEquals(2L, counters[1])
                assertEquals(0, nativeStop())
                assertEquals(-1, socket.getInputStream().read())
            }
            assertEquals(-1, nativeSnapshot(counters))
            assertThrows(ConnectException::class.java) {
                Socket().use { it.connect(address, 2_000) }
            }
        } finally {
            assertEquals(0, nativeStop())
        }
    }

    private fun awaitActive(expected: Int) {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (nativeSnapshot(counters) == 0 && counters[0] != expected.toLong() &&
            SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10)
        }
        assertEquals(0, nativeSnapshot(counters))
        assertEquals(expected.toLong(), counters[0])
    }
}

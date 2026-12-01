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
    private external fun nativeActive(): Int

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
            val address = InetSocketAddress("127.0.0.1", port)
            Socket().use { socket ->
                socket.connect(address, 2_000)
                socket.soTimeout = 2_000
                awaitActive(1)
                socket.getOutputStream().write(ByteArray(63))
                socket.shutdownOutput()
                assertEquals(-1, socket.getInputStream().read())
                awaitActive(0)
            }
            Socket().use { socket ->
                socket.connect(address, 2_000)
                socket.soTimeout = 2_000
                awaitActive(1)
                assertEquals(0, nativeStop())
                assertEquals(-1, socket.getInputStream().read())
            }
            assertEquals(-1, nativeActive())
            assertThrows(ConnectException::class.java) {
                Socket().use { it.connect(address, 2_000) }
            }
        } finally {
            assertEquals(0, nativeStop())
        }
    }

    private fun awaitActive(expected: Int) {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (nativeActive() != expected && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(10)
        }
        assertEquals(expected, nativeActive())
    }
}

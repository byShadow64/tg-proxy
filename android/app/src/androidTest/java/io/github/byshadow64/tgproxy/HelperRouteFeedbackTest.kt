package io.github.byshadow64.tgproxy

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.core.*
import io.github.byshadow64.tgproxy.ui.ConnectionCheck
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class HelperRouteFeedbackTest {
    @Test fun failedTlsChecksWarnOnlyForHelperOnlyAndClearAfterRecovery() {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AppRuntime.initialize(context)
        val state = AppRuntime.state
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!state.value.hasSavedSettings && System.nanoTime() < deadline) Thread.sleep(25)
        assertTrue(state.value.hasSavedSettings)
        assertEquals(ProxyStatus.STOPPED, state.value.status)
        val before = state.value.settings
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        ServerSocket(0, 4, loopback).use { server ->
            server.soTimeout = 8_000
            val attempts = FutureTask {
                repeat(2) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        assertTrue(socket.getInputStream().read() >= 0)
                    }
                }
            }
            thread(isDaemon = true) { attempts.run() }
            fun settings(auto: Boolean) = AppSettings(port, "7c".repeat(16), true,
                "127.0.0.1", server.localPort, "ab".repeat(32), "fixture-".repeat(6), automaticHelper = auto)
            val profile = settings(false)
            val tls = EngineEvent(EventCode.UPSTREAM_UNAVAILABLE, stage = EngineStage.TLS)
            try {
                ProxyEngine(profile.engine(), AppRuntime::event).use { engine ->
                    engine.start()
                    AppRuntime.running(profile)
                    AppRuntime.checkConnection(ConnectionAvailability.AVAILABLE)
                    attempts.get(10, TimeUnit.SECONDS)
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (state.value.connectionCheck == ConnectionCheck.RUNNING && System.nanoTime() < until)
                        Thread.sleep(25)
                    assertEquals(ConnectionCheck.HELPER_TLS, state.value.connectionCheck)
                    assertTrue(state.value.helperUnavailable)
                    assertEquals(0L, engine.snapshot().directConnections)
                    assertEquals(0L, engine.snapshot().relayConnections)
                    assertTrue(state.value.journal.any { it.message.contains(context.getString(R.string.event_helper_tls)) })
                    AppRuntime.metrics(EngineStats(replies = RouteReplies(64, RouteKind.HELPER_TLS, null)))
                    assertFalse(state.value.helperUnavailable)
                }
                AppRuntime.metrics(EngineStats(), newNetwork = true)
                AppRuntime.event(tls)
                assertFalse(state.value.helperUnavailable)
                AppRuntime.event(tls)
                assertTrue(state.value.helperUnavailable)
                AppRuntime.metrics(EngineStats(), newNetwork = true)
                assertFalse(state.value.helperUnavailable)
                for (other in listOf(settings(true), AppSettings(port, profile.secretHex))) {
                    AppRuntime.running(other)
                    repeat(3) { AppRuntime.event(tls) }
                    assertFalse(state.value.helperUnavailable)
                }
            } finally { AppRuntime.stopped() }
            assertFalse(state.value.helperUnavailable)
            assertEquals(before, state.value.settings)
        }
    }
}

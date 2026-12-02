package io.github.byshadow64.tgproxy

import android.os.SystemClock
import android.app.job.JobScheduler
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.core.EngineConfig
import io.github.byshadow64.tgproxy.core.EngineEvent
import io.github.byshadow64.tgproxy.core.EngineException
import io.github.byshadow64.tgproxy.core.EngineFailureCode
import io.github.byshadow64.tgproxy.core.EngineState
import io.github.byshadow64.tgproxy.core.EventCode
import io.github.byshadow64.tgproxy.core.HelperSettings
import io.github.byshadow64.tgproxy.core.ProxyEngine
import io.github.byshadow64.tgproxy.core.RustProxyEngine
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RustRuntimeInstrumentedTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun connectionLimitNetworkChangeAndRestartUseNativeListener() {
        requireRustBuild()
        val port = availablePort()
        val address = InetSocketAddress(loopback, port)
        val events = CopyOnWriteArrayList<EngineEvent>()
        val config = EngineConfig(port, "17".repeat(16), maxConnections = 1)
        RustProxyEngine(config, events::add).use { engine ->
            engine.start()
            assertEquals(EngineState.RUNNING, engine.snapshot().state)
            assertEquals(port, engine.snapshot().port)
            val duplicate = assertThrows(EngineException::class.java) { engine.start() }
            assertEquals(EngineFailureCode.ALREADY_RUNNING, duplicate.code)
            connect(address).use { active ->
                waitUntil { engine.snapshot().activeConnections == 1 }
                waitUntil { events.any { it.code == EventCode.CONNECTION_OPENED && it.activeConnections == 1 } }
                connect(address).use { rejected -> assertEquals(-1, rejected.getInputStream().read()) }
                assertEquals(1, engine.snapshot().activeConnections)
                assertTrue(events.any { it.code == EventCode.CONNECTION_LIMIT })
                engine.refreshRoutes()
                active.soTimeout = 350
                assertThrows(SocketTimeoutException::class.java) { active.getInputStream().read() }
                assertEquals(1, engine.snapshot().activeConnections)
                active.soTimeout = 2_000
                engine.networkChanged()
                assertEquals(-1, active.getInputStream().read())
                waitUntil { engine.snapshot().activeConnections == 0 }
            }
            connect(address).use { keptListener ->
                waitUntil { engine.snapshot().activeConnections == 1 }
                engine.stop()
                assertEquals(-1, keptListener.getInputStream().read())
            }
            assertEquals(EngineState.STOPPED, engine.snapshot().state)
            assertTrue(engine.snapshot().totalConnections >= 3L)
            assertThrows(ConnectException::class.java) { connect(address).close() }
            engine.start()
            connect(address).close()
            assertEquals(EngineState.RUNNING, engine.snapshot().state)
        }
    }

    @Test fun enabledHelperFailsBeforeBindingThePort() {
        requireRustBuild()
        val port = availablePort()
        val helper = HelperSettings("127.0.0.1", 8444, "00".repeat(32), "x".repeat(32))
        RustProxyEngine(EngineConfig(port, "17".repeat(16), helper)).use { engine ->
            val failure = assertThrows(EngineException::class.java) { engine.start() }
            assertEquals(EngineFailureCode.RUST_UNSUPPORTED_HELPER, failure.code)
            assertThrows(ConnectException::class.java) { connect(InetSocketAddress(loopback, port)).close() }
        }
    }

    @Test fun sideBySidePackageKeepsPublicUpdatesDisabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName.endsWith(".rust"))
        ActivityScenario.launch(MainActivity::class.java).use {
            assertFalse(UpdateManager.isInitializedReady)
            assertFalse(UpdateManager.check())
            assertEquals(UpdatePhase.IDLE, UpdateManager.state.value.phase)
            val finished = AtomicBoolean()
            UpdateManager.background(AtomicBoolean(), false) { finished.set(true) }
            assertTrue(finished.get())
            val jobs = context.getSystemService(JobScheduler::class.java).allPendingJobs
            assertTrue(jobs.none { job -> job.service.className == UpdateJobService::class.java.name })
        }
    }

    @Test fun appFactoryUsesRustForDirectAndKeepsBothHelperModes() {
        requireRustBuild()
        val port = availablePort()
        val direct = AppSettings(port, "17".repeat(16))
        ProxyService.createEngine(direct) {}.use { assertTrue(it is RustProxyEngine) }
        for (registered in listOf(false, true)) {
            val helper = AppSettings(
                port, direct.secretHex, helperEnabled = true, helperHost = "127.0.0.1",
                helperFingerprint = "00".repeat(32), helperToken = if (registered) "" else "x".repeat(32),
                helperRegistryManaged = registered,
            )
            ProxyService.createEngine(helper) {}.use { engine ->
                assertTrue(engine is ProxyEngine)
                engine.start()
                assertEquals(EngineState.RUNNING, engine.snapshot().state)
                assertEquals(port, engine.snapshot().port)
            }
        }
    }

    private fun requireRustBuild() {
        assumeTrue("This build includes the Rust runtime", BuildConfig.RUST_PROXY)
        assertTrue("The Rust runtime must load on this emulator", RustProxyEngine.isAvailable())
    }

    private fun availablePort() = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun connect(address: InetSocketAddress): Socket = Socket().apply {
        try {
            soTimeout = 2_000
            connect(address, 2_000)
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
        assertTrue("Expected Rust runtime state", condition())
    }
}

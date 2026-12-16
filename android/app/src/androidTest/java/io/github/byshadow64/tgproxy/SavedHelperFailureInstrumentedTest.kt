package io.github.byshadow64.tgproxy

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.core.*
import io.github.byshadow64.tgproxy.ui.ProxySettingsUi
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real service and loopback listener. Registration never leaves the in-process challenge fixture. */
@RunWith(AndroidJUnit4::class)
class SavedHelperFailureInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Challenge {
        val timeout = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
    }

    private class HeldRegistry : RegistryTransport {
        val requests = LinkedBlockingQueue<Challenge>()
        private val publicKey = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded
        val client = HelperRegistryClient(this, publicKey, object : RegistryDeviceIdentity {
            override fun publicKeySpki() = publicKey
            override fun sign(message: ByteArray): ByteArray = error("Unexpected signing after failed challenge")
        })

        override fun post(path: String, body: ByteArray, cancelled: () -> Boolean): ByteArray {
            check(path == "/v1/challenge")
            val request = Challenge()
            requests.add(request)
            while (!request.timeout.await(10, TimeUnit.MILLISECONDS)) {
                if (cancelled()) {
                    request.cancelled.countDown()
                    throw RegistryException(RegistryFailureCode.CANCELLED)
                }
            }
            throw RegistryException(RegistryFailureCode.TIMEOUT)
        }
    }

    private fun waitFor(label: String, condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (System.nanoTime() < until) { if (condition()) return; Thread.sleep(25) }
        assertTrue(label, condition())
    }

    @Suppress("DEPRECATION")
    private fun serviceGone() = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE).none { it.service.className == ProxyService::class.java.name } &&
        context.getSystemService(NotificationManager::class.java).activeNotifications.none { it.id == 1 }

    private enum class Result { TIMEOUT, CANCEL, STOP }

    @Test fun failedRegistryCheckKeepsDirectAndOffersRetry() = exercise(Result.TIMEOUT)
    @Test fun cancelRetiresOldOfferAndNetworkChangeCancelsFreshRetry() = exercise(Result.CANCEL)
    @Test fun stopDuringCheckClosesListenerAndRetiresQueuedOffer() = exercise(Result.STOP)

    @Test fun stoppedHelperTimeoutPreservesDisabledProfile() = exercise(Result.TIMEOUT, cold = true)
    @Test fun stoppedHelperCancellationRetiresTheTicket() = exercise(Result.CANCEL, cold = true)
    @Test fun notificationStopAbortsHelperStartup() = exercise(Result.STOP, cold = true)

    private fun exercise(result: Result, cold: Boolean = false) {
        assumeTrue("Requires an isolated emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
        // No launcher category, so the activity does not request a startup update check.
        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            waitFor("Runtime ready") {
                AppRuntime.state.value.let { it.hasSavedSettings && !it.isSaving && it.status == ProxyStatus.STOPPED }
            }
            val before = checkNotNull(SecureSettingsStore(context).load())
            val prefs = context.getSharedPreferences("tgproxy.private.settings", 0)
            val running = context.getSharedPreferences("tgproxy.private.running", 0)
            val key = "encrypted_v1"
            val original = checkNotNull(prefs.getString(key, null))
            val originalRunning = running.getString(key, null)
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val port = ServerSocket(0, 1, loopback).use { it.localPort }
            val direct = ProxySettingsUi(localPort = port.toString(), helperHost = "127.0.0.1",
                helperCertificateSha256 = "ab".repeat(32), helperRegistryManaged = true)
            val registry = HeldRegistry()
            val field = AppRuntime::class.java.getDeclaredField("registry").apply { isAccessible = true }
            val previousClient = field.get(AppRuntime)
            field.set(AppRuntime, registry.client)
            try {
                scenario.onActivity { AppRuntime.save(direct) }
                waitFor("Direct profile saved") { !AppRuntime.state.value.isSaving && AppRuntime.state.value.settings == direct }
                if (cold) {
                    val savedBytes = checkNotNull(prefs.getString(key, null))
                    val ticket = checkNotNull(AppRuntime.prepareHelperStart())
                    val start = Intent(context, ProxyService::class.java).setAction(ProxyService.ACTION_START_HELPER)
                        .putExtra(ProxyService.EXTRA_HELPER_OFFER, ticket)
                    scenario.onActivity { ContextCompat.startForegroundService(it, start) }
                    val request = checkNotNull(registry.requests.poll(5, TimeUnit.SECONDS))
                    assertTrue(AppRuntime.state.value.checkingHelper)
                    assertNull(AppRuntime.runningSession())
                    assertNull(AppRuntime.prepareHelperStart())
                    when (result) {
                        Result.TIMEOUT -> request.timeout.countDown()
                        Result.CANCEL -> scenario.onActivity { AppRuntime.cancelSavedHelper() }
                        Result.STOP -> scenario.onActivity {
                            it.startService(Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_STOP))
                        }
                    }
                    if (result != Result.TIMEOUT) assertTrue(request.cancelled.await(5, TimeUnit.SECONDS))
                    waitFor("Cold probe service stopped") {
                        !AppRuntime.state.value.checkingHelper && AppRuntime.state.value.status == ProxyStatus.STOPPED && serviceGone()
                    }
                    assertNull(AppRuntime.beginHelperStart(ticket))
                    assertTrue(savedBytes == prefs.getString(key, null))
                    assertTrue(AppRuntime.state.value.settings == direct)
                    assertNull(AppRuntime.telegramUri())
                    ServerSocket(port, 1, loopback).close()
                    return
                }
                scenario.onActivity {
                    ContextCompat.startForegroundService(it, Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_START))
                }
                waitFor("Direct listener running") { AppRuntime.state.value.status == ProxyStatus.RUNNING }
                val session = checkNotNull(AppRuntime.runningSession())
                val uri = checkNotNull(AppRuntime.telegramUri())
                val savedBytes = checkNotNull(prefs.getString(key, null))
                val recoveryBytes = checkNotNull(running.getString(key, null))
                fun assertDirect() {
                    assertTrue("Same listener session", AppRuntime.runningSession() == session)
                    assertTrue("Same Telegram link", AppRuntime.telegramUri() == uri)
                    assertTrue(AppRuntime.runningSettings()?.ui() == direct)
                    assertTrue("Same encrypted recovery profile", running.getString(key, null) == recoveryBytes)
                }
                fun checkIntent(offer: Long) = Intent(context, ProxyService::class.java)
                    .setAction(ProxyService.ACTION_CHECK_HELPER).putExtra(ProxyService.EXTRA_HELPER_OFFER, offer)
                fun begin(offer: Long): Challenge {
                    scenario.onActivity { it.startService(checkIntent(offer)) }
                    val request = checkNotNull(registry.requests.poll(5, TimeUnit.SECONDS)) { "No local challenge" }
                    assertTrue(AppRuntime.state.value.checkingHelper)
                    assertDirect()
                    return request
                }
                Socket(loopback, port).use { peer ->
                    // Send no MTProto bytes. Only the terminal route event is injected.
                    waitFor("Local socket accepted") { AppRuntime.state.value.metrics.activeConnections > 0 }
                    scenario.onActivity { AppRuntime.event(EngineEvent(EventCode.UPSTREAM_UNAVAILABLE)) }
                    val offer = checkNotNull(AppRuntime.state.value.helperRecoveryId)
                    val request = begin(offer)
                    when (result) {
                        Result.TIMEOUT -> request.timeout.countDown()
                        Result.CANCEL -> scenario.onActivity { AppRuntime.cancelSavedHelper() }
                        Result.STOP -> scenario.onActivity {
                            it.startService(Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_STOP))
                            it.startService(checkIntent(offer))
                        }
                    }
                    if (result != Result.TIMEOUT) assertTrue(request.cancelled.await(5, TimeUnit.SECONDS))
                    if (result == Result.STOP) {
                        waitFor("Stop wins over queued check") { AppRuntime.state.value.status == ProxyStatus.STOPPED && serviceGone() }
                        assertFalse(running.contains(key))
                        assertNull(AppRuntime.state.value.helperRecoveryId)
                        assertNull(AppRuntime.runningSession())
                        peer.soTimeout = 2_000
                        try { assertEquals(-1, peer.getInputStream().read()) }
                        catch (_: SocketException) { /* Stop can reset an unfinished handshake. */ }
                    } else {
                        waitFor("A fresh retry is available") { AppRuntime.state.value.let {
                            !it.checkingHelper && it.helperRecoveryId != null && it.helperRecoveryId != offer
                        } }
                        val retry = checkNotNull(AppRuntime.state.value.helperRecoveryId)
                        if (result == Result.CANCEL) {
                            scenario.onActivity { it.startService(checkIntent(offer)) }
                            assertNull("Stale offer started another check", registry.requests.poll(400, TimeUnit.MILLISECONDS))
                            val next = begin(retry)
                            scenario.onActivity { AppRuntime.metrics(EngineStats(activeConnections = 1), newNetwork = true) }
                            assertTrue(next.cancelled.await(5, TimeUnit.SECONDS))
                            assertNull(AppRuntime.state.value.helperRecoveryId)
                        }
                        assertDirect()
                        peer.soTimeout = 200
                        try { peer.getInputStream().read(); fail("Pending direct socket must remain open and idle") }
                        catch (_: SocketTimeoutException) { /* Still the same accepted socket. */ }
                        Socket(loopback, port).close()
                    }
                    assertFalse(AppRuntime.state.value.checkingHelper)
                    assertTrue("Saved profile unchanged", savedBytes == prefs.getString(key, null))
                    assertTrue(SecureSettingsStore(context).load()?.ui() == direct && AppRuntime.state.value.settings == direct)
                }
            } finally {
                try {
                    scenario.onActivity {
                        AppRuntime.cancelSavedHelper()
                        it.stopService(Intent(it, ProxyService::class.java))
                    }
                    waitFor("Listener cleanup") { serviceGone() && AppRuntime.state.value.status == ProxyStatus.STOPPED }
                    scenario.onActivity { AppRuntime.save(before.ui()) }
                    waitFor("Original profile restored") { !AppRuntime.state.value.isSaving && AppRuntime.state.value.settings == before.ui() }
                } finally {
                    field.set(AppRuntime, previousClient)
                    assertTrue(prefs.edit().putString(key, original).commit())
                    assertTrue(running.edit().putString(key, originalRunning).commit())
                }
            }
        }
    }
}

package io.github.byshadow64.tgproxy

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.ui.ProxySettingsUi
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class ProxyServiceInstrumentedTest {
    private fun networkWakeHeld(): Boolean = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys power")).use {
        it.bufferedReader().readText().lineSequence().any { line -> line.contains("PARTIAL_WAKE_LOCK") && line.contains("TGProxy:ActiveNetwork") }
    }
    private fun waitUntil(condition: () -> Boolean) {
        val end = System.nanoTime() + 12_000_000_000L
        while (System.nanoTime() < end) { if (condition()) return; Thread.sleep(50) }
        assertTrue("Expected lifecycle condition was not reached", condition())
    }
    @Test fun foregroundStopActionClosesPendingHandshakeAndRestartWorks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val originalSettings = SecureSettingsStore(context).load()
        val recovery = SecureSettingsStore(context, prefsName = "tgproxy.private.running")
        val privatePrefs = context.getSharedPreferences("tgproxy.private.settings", 0)
        val originalCiphertext = privatePrefs.getString("encrypted_v1", null)
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil { AppRuntime.state.value.hasSavedSettings && !AppRuntime.state.value.isSaving && AppRuntime.state.value.status == ProxyStatus.STOPPED }
            scenario.onActivity { AppRuntime.save(ProxySettingsUi(localPort = port.toString())) }
            waitUntil { !AppRuntime.state.value.isSaving && AppRuntime.state.value.settings.localPort == port.toString() }
            fun start() = scenario.onActivity { ContextCompat.startForegroundService(it, Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_START)) }
            fun stop() = scenario.onActivity { it.startService(Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_STOP)) }
            try {
                start(); waitUntil { AppRuntime.state.value.status == ProxyStatus.RUNNING }
                assertEquals(port, recovery.load()?.port)
                scenario.onActivity { ContextCompat.startForegroundService(it,
                    Intent(it, ProxyService::class.java).setAction("obsolete-internal-command")) }
                Thread.sleep(300)
                assertEquals("Obsolete command must preserve the active listener", ProxyStatus.RUNNING, AppRuntime.state.value.status)
                assertFalse("Quiet listener must not hold CPU awake", networkWakeHeld())
                val uri = AppRuntime.telegramUri()
                assertEquals("127.0.0.1", uri!!.getQueryParameter("server"))
                assertEquals(port.toString(), uri.getQueryParameter("port"))
                assertTrue(uri.getQueryParameter("secret")!!.matches(Regex("dd[0-9a-f]{32}")))
                val pending = Socket(loopback, port).apply { soTimeout = 4000 }
                try {
                    waitUntil { AppRuntime.state.value.metrics.activeConnections > 0 }
                    waitUntil { networkWakeHeld() }
                    // A stale local entry may retry beside a pending socket. These
                    // rejects must not keep the CPU awake or abort the pending read.
                    repeat(40) {
                        Socket(loopback, port).use { client ->
                            client.soTimeout = 2_000
                            client.getOutputStream().write(ByteArray(64))
                            assertEquals(-1, client.getInputStream().read())
                        }
                        Thread.sleep(110L)
                    }
                    assertFalse("Rejected headers renewed the wake lock", networkWakeHeld())
                    waitUntil { AppRuntime.state.value.metrics.activeConnections == 1 }
                    val notifications = context.getSystemService(NotificationManager::class.java).activeNotifications
                    val notification = notifications.single { it.packageName == context.packageName }.notification
                    assertTrue(notification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
                    val icon = requireNotNull(notification.smallIcon.loadDrawable(context))
                    val mask = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
                    icon.setBounds(0, 0, mask.width, mask.height)
                    icon.draw(android.graphics.Canvas(mask))
                    fun alpha(x: Int, y: Int) = android.graphics.Color.alpha(mask.getPixel(x, y))
                    assertTrue("The small icon must have a transparent background", alpha(4, 4) == 0)
                    assertTrue("Missing TG route", alpha(48, 48) > 200)
                    assertTrue("Missing T cutout", alpha(21, 74) < 30 && alpha(13, 74) > 200)
                    assertTrue("Missing G cutout", alpha(82, 26) < 30 && alpha(76, 20) > 200)
                    val stopAction = notification.actions.single { it.title.toString() == context.getString(R.string.service_stop) }
                    assertNotNull(stopAction.actionIntent)
                    assertEquals(stopAction, notification.actions.first())
                    val reconnect = notification.actions.single { it.title.toString() == context.getString(R.string.connection_reconnect) }
                    assertNotNull(reconnect.actionIntent)
                    assertNotEquals(stopAction.actionIntent, reconnect.actionIntent)
                    if (Build.VERSION.SDK_INT >= 31) assertTrue(reconnect.actionIntent.isImmutable)
                    assertNotNull("Collapsed notification must expose a stop control", notification.contentView)
                    assertNotNull(notification.bigContentView)
                    instrumentation.runOnMainSync {
                        val compact = notification.contentView.apply(context, null)
                        val retry = compact.findViewById<android.widget.ImageButton>(R.id.notification_reconnect)
                        assertEquals(android.view.View.VISIBLE, retry.visibility)
                        assertEquals(context.getString(R.string.connection_reconnect), retry.contentDescription.toString())
                        assertTrue(retry.hasOnClickListeners())
                        val button = compact.findViewById<android.widget.TextView>(R.id.notification_stop)
                        assertEquals(context.getString(R.string.notification_stop_short), button.text.toString())
                        assertEquals(context.getString(R.string.service_stop), button.contentDescription.toString())
                        assertEquals(android.view.View.VISIBLE, button.visibility)
                        assertNotNull("Compact Stop needs its own contrasting surface", button.background)
                        val density = context.resources.displayMetrics.density
                        val stopBackground = android.graphics.Bitmap.createBitmap((96 * density).toInt(), (48 * density).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
                        button.background.setBounds(0, 0, stopBackground.width, stopBackground.height)
                        button.background.draw(android.graphics.Canvas(stopBackground))
                        assertTrue("Compact Stop text must remain legible on either native shade", androidx.core.graphics.ColorUtils.calculateContrast(
                            button.currentTextColor, stopBackground.getPixel(stopBackground.width / 2, stopBackground.height / 2)) >= 4.5)
                        stopBackground.recycle()
                        val expanded = notification.bigContentView.apply(context, null)
                        assertEquals(android.view.View.GONE, expanded.findViewById<android.view.View>(R.id.notification_reconnect).visibility)
                        assertEquals(android.view.View.GONE, expanded.findViewById<android.widget.TextView>(R.id.notification_stop).visibility)
                        assertEquals(context.getString(R.string.service_notification), expanded.findViewById<android.widget.TextView>(R.id.notification_title).text.toString())
                        // Invoke the actual PendingIntent wired into the compact RemoteViews.
                        assertTrue(button.performClick())
                    }
                    waitUntil { AppRuntime.state.value.status == ProxyStatus.STOPPED }
                    assertNull(recovery.load())
                    waitUntil { !networkWakeHeld() }
                    assertEquals(-1, pending.getInputStream().read())
                } finally { pending.close() }
                assertNull(AppRuntime.telegramUri())
                ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(loopback, port)) }
                // Repeated user commands must leave only the last requested listener running.
                repeat(3) { start(); stop() }
                start(); waitUntil { AppRuntime.state.value.status == ProxyStatus.RUNNING }
                Socket(loopback, port).close()
                // Leaving the activity must not stop an explicitly started foreground proxy.
                scenario.moveToState(Lifecycle.State.CREATED)
                Thread.sleep(200)
                assertEquals(ProxyStatus.RUNNING, AppRuntime.state.value.status)
                scenario.moveToState(Lifecycle.State.RESUMED)
                stop(); waitUntil { AppRuntime.state.value.status == ProxyStatus.STOPPED }
                ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(loopback, port)) }
            } finally {
                scenario.onActivity { it.stopService(Intent(it, ProxyService::class.java)) }
                waitUntil { AppRuntime.state.value.status == ProxyStatus.STOPPED }
                if (originalSettings != null && originalCiphertext != null) {
                    scenario.onActivity { AppRuntime.save(originalSettings.ui()) }
                    waitUntil { !AppRuntime.state.value.isSaving && AppRuntime.state.value.settings == originalSettings.ui() }
                    assertTrue(privatePrefs.edit().putString("encrypted_v1", originalCiphertext).commit())
                }
            }
        }
    }

    @Test fun changingPaletteAndIconReappliesTheLiveNotificationWithoutReconnecting() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val store = AppearancePreferences.from(context)
        val initial = store.read(LauncherIcons.current(context))
        fun current() = manager.activeNotifications.singleOrNull { it.id == 1 }?.notification
        if (Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil { AppRuntime.state.value.hasSavedSettings && !AppRuntime.state.value.isSaving }
            assertEquals(ProxyStatus.STOPPED, AppRuntime.state.value.status)
            try {
                scenario.onActivity { ContextCompat.startForegroundService(it,
                    Intent(it, ProxyService::class.java).setAction(ProxyService.ACTION_START)) }
                waitUntil { AppRuntime.state.value.status == ProxyStatus.RUNNING && current()?.actions?.size == 2 }
                val session = requireNotNull(AppRuntime.runningSession())
                val first = requireNotNull(current())
                lateinit var compact: android.view.View
                instrumentation.runOnMainSync { compact = first.contentView.apply(context, null) }
                val loopback = InetAddress.getByName("127.0.0.1")
                Socket(loopback, requireNotNull(AppRuntime.telegramUri()).getQueryParameter("port")!!.toInt()).use { socket ->
                    waitUntil { AppRuntime.state.value.metrics.activeConnections > 0 }
                    assertEquals(R.mipmap.ic_proxy_system, context.applicationInfo.icon)
                    assertNull(first.getLargeIcon())
                    fun checkChoice(style: GlassStyle, icon: GlassStyle, color: Int, background: Int, iconColor: Int = color) {
                        val before = requireNotNull(current()).`when`
                        scenario.onActivity {
                            assertTrue(LauncherIcons.apply(it, icon.id))
                            store.save(initial.copy(style = style, icon = icon))
                        }
                        waitUntil {
                            val posted = current()
                            posted != null && posted.`when` != before && posted.color == context.getColor(iconColor)
                        }
                        val posted = requireNotNull(current())
                        assertNull("Only the icon next to the title should be present", posted.getLargeIcon())
                        val mark = requireNotNull(posted.smallIcon.loadDrawable(context)).toBitmap(96, 96)
                        val markPixels = IntArray(96 * 96)
                        mark.getPixels(markPixels, 0, 96, 0, 0, 96, 96)
                        assertTrue("The icon must follow the launcher selection", markPixels.any { it == context.getColor(iconColor) })
                        assertEquals(session, AppRuntime.runningSession())
                        assertEquals(first.actions.map { it.actionIntent }, posted.actions.map { it.actionIntent })
                        instrumentation.runOnMainSync {
                            posted.contentView.reapply(context, compact)
                            val retry = compact.findViewById<android.widget.ImageButton>(R.id.notification_reconnect)
                            val pixels = IntArray(96 * 96)
                            retry.drawable.toBitmap(96, 96).getPixels(pixels, 0, 96, 0, 0, 96, 96)
                            assertTrue("Reconnect must follow the palette", pixels.any { it == context.getColor(color) })
                            val stop = compact.findViewById<android.widget.TextView>(R.id.notification_stop)
                            val fill = stop.background.toBitmap(240, 120).getPixel(120, 60)
                            assertEquals(background, fill)
                            assertTrue(ColorUtils.calculateContrast(stop.currentTextColor, fill) >= 4.5)
                        }
                    }
                    checkChoice(GlassStyle.SAPPHIRE, GlassStyle.SAPPHIRE, R.color.notification_action_sapphire, 0xFF043F99.toInt())
                    checkChoice(GlassStyle.SAPPHIRE, GlassStyle.AMBER, R.color.notification_action_sapphire, 0xFF043F99.toInt(),
                        R.color.notification_action_amber)
                    checkChoice(GlassStyle.PEARL, GlassStyle.AMBER, R.color.notification_action_pearl, 0xFF503392.toInt(),
                        R.color.notification_action_amber)
                    checkChoice(GlassStyle.AMBER, GlassStyle.PEARL, R.color.notification_action_amber, 0xFF803300.toInt(),
                        R.color.notification_action_pearl)
                    checkChoice(GlassStyle.EMERALD, GlassStyle.EMERALD, R.color.notification_action, 0xFF006B57.toInt())
                    socket.soTimeout = 250
                    assertThrows(java.net.SocketTimeoutException::class.java) { socket.getInputStream().read() }
                }
            } finally {
                scenario.onActivity { it.stopService(Intent(it, ProxyService::class.java)) }
                waitUntil { AppRuntime.state.value.status == ProxyStatus.STOPPED && current() == null }
                assertTrue(LauncherIcons.apply(context, initial.icon.id))
                store.save(initial)
                instrumentation.waitForIdleSync()
                assertNull(current())
            }
        }
    }

    @Test fun staleForegroundStartsCleanUpWithoutAndroidDeadlineCrash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil { AppRuntime.state.value.hasSavedSettings && !AppRuntime.state.value.isSaving }
            assertEquals(ProxyStatus.STOPPED, AppRuntime.state.value.status)
            for (action in listOf<String?>(null, "obsolete-internal-command")) {
                scenario.onActivity { ContextCompat.startForegroundService(it, Intent(it, ProxyService::class.java).setAction(action)) }
                Thread.sleep(300)
                waitUntil {
                    @Suppress("DEPRECATION")
                    val running = context.getSystemService(android.app.ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                    running.none { it.service.className == ProxyService::class.java.name } &&
                        context.getSystemService(NotificationManager::class.java).activeNotifications.none { it.id == 1 }
                }
            }
            // The framework reports a missed foreground promotion asynchronously.
            Thread.sleep(6_000)
            assertEquals(ProxyStatus.STOPPED, AppRuntime.state.value.status)
        }
    }
}

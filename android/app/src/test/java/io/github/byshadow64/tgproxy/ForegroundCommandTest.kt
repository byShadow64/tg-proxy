package io.github.byshadow64.tgproxy

import org.junit.Assert.*
import org.junit.Test

class ForegroundCommandTest {
    @Test fun reconnectFromNotificationRequiresItsOwnLiveAppliedSession() {
        val applied = AppSettings(port = 15678, secretHex = "45".repeat(16))
        try {
            AppRuntime.running(applied)
            val first = checkNotNull(AppRuntime.runningSession())
            assertSame(applied, AppRuntime.reconnectSettings(first, listenerRunning = true))
            assertNull(AppRuntime.reconnectSettings(first, listenerRunning = false))
            assertNull(AppRuntime.reconnectSettings(null, listenerRunning = true))
            AppRuntime.setStatus(io.github.byshadow64.tgproxy.ui.ProxyStatus.STARTING)
            assertNull(AppRuntime.reconnectSettings(first, listenerRunning = true))
            AppRuntime.running(applied)
            val second = checkNotNull(AppRuntime.runningSession())
            assertNull(AppRuntime.reconnectSettings(first, listenerRunning = true))
            assertSame(applied, AppRuntime.reconnectSettings(second, listenerRunning = true))
            AppRuntime.setStatus(io.github.byshadow64.tgproxy.ui.ProxyStatus.STOPPING)
            assertNull(AppRuntime.reconnectSettings(second, listenerRunning = true))
            AppRuntime.stopped()
            assertNull(AppRuntime.reconnectSettings(second, listenerRunning = true))
            AppRuntime.running(applied)
            assertNull(AppRuntime.reconnectSettings(second, listenerRunning = true))
        } finally { AppRuntime.stopped() }
    }

    @Test fun delayedApplyCannotRestartAfterStopEvenWhenTheSameProfileStartsAgain() {
        val settings = AppSettings(secretHex = "12".repeat(16))
        val pending = PendingForegroundCommand()
        try {
            AppRuntime.running(settings)
            val requested = checkNotNull(AppRuntime.runningSession())
            assertTrue(AppRuntime.canRestart(requested))
            assertFalse(AppRuntime.canRestart(null))
            assertTrue(pending.request(ForegroundCommand.Start(ProxyService.ACTION_RESTART, requested)))
            AppRuntime.setStatus(io.github.byshadow64.tgproxy.ui.ProxyStatus.STOPPING)
            assertFalse(AppRuntime.canRestart(requested))
            AppRuntime.stopped()
            assertFalse(AppRuntime.canRestart(requested))
            AppRuntime.running(settings)
            pending.permissionReturned()
            val delayed = pending.take(started = true) as ForegroundCommand.Start
            assertEquals(requested, delayed.restartSession)
            assertFalse(AppRuntime.canRestart(delayed.restartSession))
            assertTrue(AppRuntime.canRestart(AppRuntime.runningSession()))
            assertSame(settings, AppRuntime.runningSettings())
        } finally { AppRuntime.stopped() }
    }

    @Test fun permissionResultWaitsForStartedActivityAndIsConsumedExactlyOnce() {
        val pending = PendingForegroundCommand()
        val command = ForegroundCommand.Start("start")
        assertTrue(pending.request(command))
        assertNull(pending.take(started = true))
        pending.permissionReturned()
        assertNull(pending.take(started = false))
        assertEquals(command, pending.take(started = true))
        assertNull(pending.take(started = true))
    }

    @Test fun repeatedRequestCannotReplaceTheCommandAwaitingPermission() {
        val pending = PendingForegroundCommand()
        val first = ForegroundCommand.ConnectHelper("192.0.2.10")
        assertTrue(pending.request(first))
        assertFalse(pending.request(ForegroundCommand.ProbeSsh("192.0.2.11", "22", "root")))
        pending.permissionReturned()
        assertEquals(first, pending.take(started = true))
        assertTrue(pending.request(ForegroundCommand.Start("start")))
        assertNull(pending.take(started = true))
    }
}

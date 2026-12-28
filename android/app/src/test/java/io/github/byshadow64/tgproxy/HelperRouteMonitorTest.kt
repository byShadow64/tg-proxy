package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineEvent
import io.github.byshadow64.tgproxy.core.EngineStage
import io.github.byshadow64.tgproxy.core.EventCode
import io.github.byshadow64.tgproxy.ui.ConnectionCheck
import org.junit.Assert.*
import org.junit.Test

class HelperRouteMonitorTest {
    private var time = 0L
    private val route = HelperRouteMonitor { time }

    @Test fun onlyRepeatedTerminalFailuresShowTheHint() {
        assertTrue(EngineEvent(EventCode.UPSTREAM_UNAVAILABLE, stage = EngineStage.TLS).failedHelperRoute())
        assertTrue(EngineEvent(EventCode.TIMEOUT, stage = EngineStage.HELPER_LEASE).failedHelperRoute())
        assertTrue(EngineEvent(EventCode.HELPER_DISCONNECTED).failedHelperRoute())
        for (event in listOf(
            EngineEvent(EventCode.CONNECTION_OPENED), EngineEvent(EventCode.CONNECTION_CLOSED),
            EngineEvent(EventCode.INVALID_HANDSHAKE), EngineEvent(EventCode.HELPER_BUSY_RETRY),
            EngineEvent(EventCode.ROUTE_ATTEMPT_FAILED, stage = EngineStage.TLS),
            EngineEvent(EventCode.TIMEOUT, stage = EngineStage.CLIENT_HANDSHAKE),
            EngineEvent(EventCode.TIMEOUT, stage = EngineStage.WRITE),
        )) assertFalse(event.toString(), event.failedHelperRoute())
        route.failed()
        assertFalse(route.unavailable)
        time += 20_001
        route.failed()
        assertFalse(route.unavailable)
        time += 500
        route.failed()
        assertTrue(route.unavailable)
        route.sample(0)
        assertTrue(route.unavailable)
        route.sample(100)
        assertFalse(route.unavailable)
    }

    @Test fun payloadOnAnotherConnectionPreventsFalseAlarmAndNetworkChangeClearsHistory() {
        route.sample(42)
        repeat(4) { time += 1_000; route.failed() }
        assertFalse(route.unavailable)
        time += 2_000
        route.failed()
        assertFalse(route.unavailable)
        route.sample(42)
        route.failed()
        assertTrue(route.unavailable)
        route.reset()
        assertFalse(route.unavailable)
        route.failed()
        assertFalse(route.unavailable)
        route.sample(1)
        route.failed()
        assertFalse(route.unavailable)
    }

    @Test fun explicitCheckRequiresBothClassesToFailAndClearOnEitherReply() {
        for (result in listOf(ConnectionCheck.HELPER, ConnectionCheck.HELPER_CONNECT,
            ConnectionCheck.HELPER_TLS, ConnectionCheck.HELPER_ACCESS)) {
            for (success in listOf(ConnectionCheck.CHAT_FAILED, ConnectionCheck.MEDIA_FAILED, ConnectionCheck.PASSED)) {
                route.reset()
                route.checked(result)
                assertTrue(route.unavailable)
                route.checked(success)
                assertFalse(route.unavailable)
            }
        }
        route.reset()
        for (ignored in listOf(null, ConnectionCheck.OFFLINE, ConnectionCheck.STOPPED,
            ConnectionCheck.LOCAL, ConnectionCheck.NO_REPLY, ConnectionCheck.RUNNING)) {
            route.checked(ignored)
            assertFalse(route.unavailable)
        }
    }
}

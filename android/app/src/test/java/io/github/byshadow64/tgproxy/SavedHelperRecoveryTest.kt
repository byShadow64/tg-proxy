package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineEvent
import io.github.byshadow64.tgproxy.core.EngineStage
import io.github.byshadow64.tgproxy.core.EventCode
import io.github.byshadow64.tgproxy.ui.ConnectionQuality
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import io.github.byshadow64.tgproxy.ui.TgProxyUiState
import io.github.byshadow64.tgproxy.ui.UiMetrics
import org.junit.Assert.*
import org.junit.Test

class SavedHelperRecoveryTest {
    private fun profile(enabled: Boolean = false, managed: Boolean = true, host: String = "192.0.2.10",
                        secret: String = "23".repeat(16)) =
        AppSettings(2443, secret, enabled, host, 8444, "ab".repeat(32), if (managed) "" else "manual".repeat(6), managed)

    private fun state(saved: AppSettings) = TgProxyUiState(settings = saved.ui(), status = ProxyStatus.RUNNING,
        runningPort = saved.port, hasSavedSettings = true)

    @Test fun recoveryOnlyEnablesTheVerifiedEndpointAndPreservesTelegramLink() {
        val saved = profile()
        val applied = SettingsCodec.decode(SettingsCodec.encode(saved))
        val enabled = checkNotNull(state(saved).savedHelperRecovery(applied, saved))
        assertEquals(saved.ui().copy(helperEnabled = true), enabled)
        val next = checkNotNull(SettingsValidation.parse(enabled, saved).settings)
        assertEquals(saved.port, next.port)
        assertEquals(saved.secretHex, next.secretHex)
        assertTrue(next.helperToken.isEmpty())
        assertNotNull(AppRuntime.helperConnectionProvider(next))
    }

    @Test fun noRecoveryForManualMissingEnabledOrMismatchedProfiles() {
        for (saved in listOf(profile(managed = false), profile(enabled = true), profile(host = ""))) {
            assertNull(state(saved).savedHelperRecovery(saved, saved))
        }
        val saved = profile()
        assertNull(state(saved).savedHelperRecovery(profile(host = "192.0.2.13"), saved))
        assertNull(state(saved).savedHelperRecovery(saved, profile(secret = "33".repeat(16))))
        assertNull(state(saved).savedHelperRecovery(saved, null))
        assertNull(state(saved).copy(isSaving = true).savedHelperRecovery(saved, saved))
        assertNull(state(saved).copy(status = ProxyStatus.STOPPED).savedHelperRecovery(saved, saved))
        val idle = state(saved).copy(metrics = UiMetrics(quality = ConnectionQuality(lastReplyAgeSeconds = 36_000)))
        assertNull(idle.savedHelperRecovery(saved, saved))
    }

    @Test fun noRecoveryForAnIsolatedRouteCandidateOrMalformedLocalTraffic() {
        assertFalse(EngineEvent(EventCode.ROUTE_ATTEMPT_FAILED, stage = EngineStage.TLS).failedUpstream())
        assertFalse(EngineEvent(EventCode.TIMEOUT, stage = EngineStage.CLIENT_HANDSHAKE).failedUpstream())
        assertFalse(EngineEvent(EventCode.INVALID_HANDSHAKE).failedUpstream())
        assertTrue(EngineEvent(EventCode.UPSTREAM_UNAVAILABLE).failedUpstream())
        assertTrue(EngineEvent(EventCode.TIMEOUT, stage = EngineStage.FIRST_REPLY).failedUpstream())
    }
}

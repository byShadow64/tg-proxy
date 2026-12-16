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

    @Test fun stoppedShortcutNeedsTheExactDisabledRegisteredProfile() {
        val saved = profile()
        val stopped = state(saved).copy(status = ProxyStatus.STOPPED, runningPort = null)
        val enabled = checkNotNull(stopped.savedHelperStart(saved))
        assertEquals(saved.ui().copy(helperEnabled = true), enabled.ui())
        assertEquals(saved.secretHex, enabled.secretHex)
        assertNull(stopped.savedHelperStart(null))
        assertNull(stopped.savedHelperStart(profile(host = "192.0.2.11")))
        assertNull(stopped.copy(isSaving = true).savedHelperStart(saved))
        assertNull(stopped.copy(checkingHelper = true).savedHelperStart(saved))
        assertNull(stopped.copy(hasSavedSettings = false).savedHelperStart(saved))
        assertNull(state(saved).savedHelperStart(saved))
        for (invalid in listOf(profile(managed = false), profile(enabled = true), profile(host = ""))) {
            assertNull(stopped.copy(settings = invalid.ui()).savedHelperStart(invalid))
        }
    }

    @Test fun stoppedAttemptDoesNotSurviveCancelOrAnotherStart() {
        val saved = profile()
        val attempt = HelperAttempt(71, null, saved, profile(enabled = true))
        val probing = state(saved).copy(status = ProxyStatus.STOPPED, runningPort = null,
            checkingHelper = true, helperRecoveryId = 71L)
        assertTrue(attempt.current(probing, null, saved))
        assertFalse(attempt.current(probing.copy(checkingHelper = false), null, saved))
        assertFalse(attempt.current(probing.copy(helperRecoveryId = 72L), null, saved))
        assertFalse(attempt.current(probing.copy(status = ProxyStatus.STARTING), null, saved))
        assertFalse(attempt.current(probing, "replacement", saved))
        assertFalse(attempt.current(probing, null, profile()))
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

    @Test fun onlyTheSameUnansweredListenerCanApplyTheProbedProfile() {
        val saved = profile()
        val attempt = HelperAttempt(12, "first", saved, profile(enabled = true))
        val probing = state(saved).copy(checkingHelper = true, helperRecoveryId = 12L)
        assertTrue(attempt.current(probing, "first", saved))
        assertFalse(attempt.current(probing, "second", saved))
        assertFalse(attempt.current(probing, "first", profile()))
        assertFalse(attempt.current(probing.copy(helperRecoveryId = 13L), "first", saved))
        assertFalse(attempt.current(probing.copy(checkingHelper = false), "first", saved))
        assertFalse(attempt.current(probing.copy(status = ProxyStatus.STOPPING), "first", saved))
        assertFalse(attempt.current(probing.copy(isSaving = true), "first", saved))
        val answered = probing.copy(metrics = UiMetrics(quality = ConnectionQuality(lastReplyAgeSeconds = 0)))
        assertFalse(attempt.current(answered, "first", saved))
    }

    @Test fun failedCommitAtEitherStoreRestoresBothProfiles() {
        val initial = profile()
        val attempt = HelperAttempt(1, "session", initial, profile(enabled = true))
        for (failAt in listOf(1, 2)) {
            var resume = initial
            var user = initial
            var writes = 0
            fun record() { if (++writes == failAt) throw StoreException() }
            assertThrows(StoreException::class.java) {
                attempt.persist({ resume = it; record() }, { user = it; record() }, { fail("Live profile cleared") })
            }
            assertSame(initial, resume)
            assertSame(initial, user)
        }
    }

    @Test fun coldStartRollbackNeverCreatesAnUnrequestedResumeProfile() {
        val saved = profile()
        val enabled = profile(enabled = true)
        val attempt = HelperAttempt(72, null, saved, enabled)
        var resume: AppSettings? = null
        var user = saved
        assertThrows(StoreException::class.java) {
            attempt.persist({ resume = it }, { user = it; if (it === enabled) throw StoreException() }, { resume = null })
        }
        assertNull(resume)
        assertSame(saved, user)
    }

    @Test fun noRecoveryForAnIsolatedRouteCandidateOrMalformedLocalTraffic() {
        assertFalse(EngineEvent(EventCode.ROUTE_ATTEMPT_FAILED, stage = EngineStage.TLS).failedUpstream())
        assertFalse(EngineEvent(EventCode.TIMEOUT, stage = EngineStage.CLIENT_HANDSHAKE).failedUpstream())
        assertFalse(EngineEvent(EventCode.INVALID_HANDSHAKE).failedUpstream())
        assertTrue(EngineEvent(EventCode.UPSTREAM_UNAVAILABLE).failedUpstream())
        assertTrue(EngineEvent(EventCode.TIMEOUT, stage = EngineStage.FIRST_REPLY).failedUpstream())
    }
}

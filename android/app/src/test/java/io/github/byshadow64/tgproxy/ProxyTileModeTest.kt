package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.ui.*
import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyTileModeTest {
    private val saved = TgProxyUiState(hasSavedSettings = true)

    @Test fun onlyRunningListenerIsActiveAndCanBeStoppedWithoutNotifications() {
        assertEquals(ProxyTileMode.OFF, saved.tileMode(true))
        assertEquals(ProxyTileMode.OPEN, saved.tileMode(false))
        assertEquals(ProxyTileMode.OPEN, TgProxyUiState().tileMode(true))
        assertEquals(ProxyTileMode.ERROR, saved.copy(status = ProxyStatus.ERROR).tileMode(true))
        val running = saved.copy(status = ProxyStatus.RUNNING, runningPort = 1443)
        assertEquals(ProxyTileMode.ON, running.tileMode(true))
        assertEquals(ProxyTileMode.ON, running.copy(checkingHelper = true).tileMode(false))
    }

    @Test fun coldProcessAndPendingForegroundCommandsAreDifferent() {
        val cold = TgProxyUiState(status = ProxyStatus.STARTING)
        assertEquals(ProxyTileMode.OFF, cold.tileMode(true))
        assertEquals(ProxyTileMode.OPEN, cold.tileMode(false))
        assertEquals(ProxyTileMode.STARTING, saved.copy(status = ProxyStatus.STARTING).tileMode(true))
        assertEquals(ProxyTileMode.STOPPING, saved.copy(status = ProxyStatus.STOPPING).tileMode(true))
    }

    @Test fun tileDoesNotRaceWithEnrollmentSshSetupOrSaving() {
        assertEquals(ProxyTileMode.BUSY, saved.copy(isSaving = true).tileMode(true))
        assertEquals(ProxyTileMode.BUSY, saved.copy(checkingHelper = true).tileMode(true))
        assertEquals(ProxyTileMode.BUSY, saved.copy(pairingStatus = PairingStatus.CONNECTING).tileMode(true))
        for (phase in SshSetupPhase.entries) {
            val busy = phase in setOf(SshSetupPhase.PROBING, SshSetupPhase.CONFIRM_HOST_KEY,
                SshSetupPhase.READY, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)
            assertEquals(phase.name, if (busy) ProxyTileMode.BUSY else ProxyTileMode.OFF,
                saved.copy(sshSetup = SshSetupUiState(phase = phase)).tileMode(true))
        }
    }
}

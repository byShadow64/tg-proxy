package io.github.byshadow64.tgproxy

import android.content.Intent

import io.github.byshadow64.tgproxy.core.UpdateFailureCode
import io.github.byshadow64.tgproxy.core.AndroidUpdateChannel
import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    @Test fun channelStaysLockedDuringRestoreCachedCheckAndAutomaticInstall() {
        val active = UpdateUiState(taskActive = true)
        for (phase in UpdatePhase.entries) assertFalse(active.copy(phase = phase).canChangeChannel)
        for (phase in listOf(UpdatePhase.AVAILABLE, UpdatePhase.READY, UpdatePhase.ERROR))
            assertTrue(active.copy(phase = phase, taskActive = false).canChangeChannel)
        for (phase in listOf(UpdatePhase.INSTALLING, UpdatePhase.CONFIRM))
            assertFalse(active.copy(phase = phase, taskActive = false).canChangeChannel)
    }

    @Test fun failedChannelSaveKeepsExistingVerifiedOfferAndExplainsTheFailure() {
        val ready = UpdateUiState(phase = UpdatePhase.READY, stableChannel = false, version = "0.1.39-dev",
            lastChecked = 200, total = 123, bytes = 123)
        assertEquals(ready.copy(errorRes = R.string.update_channel_save_error), ready.channelSaveFailed())
    }

    @Test fun stableBuildIgnoresOldDevPreferenceAndDevCanOptIn() {
        assertEquals(AndroidUpdateChannel.DEV, UpdatePolicy.channel(false, false))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(false, true))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(true, false))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(true, true))
    }

    @Test fun explicitDevChoiceSurvivesRestartButNotAManualStableUpgrade() {
        val installed = BuildConfig.VERSION_CODE
        assertEquals(AndroidUpdateChannel.DEV, UpdatePolicy.channel(true, false, installed))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(true, false, installed - 1))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(true, true, installed))
        assertEquals(AndroidUpdateChannel.DEV, UpdatePolicy.channel(false, false, installed - 1))
        assertEquals(AndroidUpdateChannel.STABLE, UpdatePolicy.channel(false, true, installed - 1))
    }

    @Test fun freshLauncherActivityIsEligibleButRestoredActivityIsNot() {
        assertTrue(UpdatePolicy.isLauncherStart(Intent.ACTION_MAIN, launcherCategory = true, restoring = false))
        assertFalse(UpdatePolicy.isLauncherStart(Intent.ACTION_MAIN, launcherCategory = true, restoring = true))
    }

    @Test fun incomingLinkNotificationAndNonLauncherMainAreNotStartupAttempts() {
        assertFalse(UpdatePolicy.isLauncherStart(Intent.ACTION_VIEW, launcherCategory = true, restoring = false))
        assertFalse(UpdatePolicy.isLauncherStart(null, launcherCategory = false, restoring = false))
        assertFalse(UpdatePolicy.isLauncherStart(Intent.ACTION_MAIN, launcherCategory = false, restoring = false))
    }

    @Test fun legacyCancellationTargetsOnlyTheRetiredUpdateJobs() {
        val cancelled = mutableListOf<Int>()
        UpdateManager.cancelLegacyJobs { cancelled.add(it) }
        assertEquals(2, cancelled.size)
        assertEquals(setOf(6106, 6108), cancelled.toSet())
    }

    @Test fun rememberedHigherVersionCannotBeReplacedOrReplayedWithDifferentBytes() {
        val original = "a".repeat(64)
        val different = "b".repeat(64)
        assertTrue(UpdatePolicy.acceptsVersion(7, original, 0, null))
        assertTrue(UpdatePolicy.acceptsVersion(7, original, 7, original))
        assertFalse(UpdatePolicy.acceptsVersion(6, original, 7, original))
        assertFalse(UpdatePolicy.acceptsVersion(7, different, 7, original))
        assertFalse(UpdatePolicy.acceptsVersion(7, original, 7, null))
        assertTrue(UpdatePolicy.acceptsVersion(8, different, 7, original))
        assertFalse(UpdatePolicy.acceptsVersion(8, different, -1, null))
    }

    @Test fun installerFailureRetainsAnOfflineRetryOnlyForAStillVerifiedApk() {
        val installing = UpdateUiState(
            phase = UpdatePhase.INSTALLING, version = "0.1.13-dev",
            notes = "Verified test offer", bytes = 4096, total = 4096,
        )
        val retained = installing.installationFailed(hasVerifiedApk = true)
        assertEquals(installing.copy(phase = UpdatePhase.READY, errorRes = R.string.update_install_error), retained)
        assertFalse(retained.busy)
        val invalidated = installing.installationFailed(hasVerifiedApk = false)
        assertEquals(UpdatePhase.ERROR, invalidated.phase)
        assertEquals(R.string.update_install_error, invalidated.errorRes)
    }

    @Test fun networkLossKeepsVerifiedApkAndSignedOfferUsable() {
        val checking = UpdateUiState(
            phase = UpdatePhase.CHECKING, version = "0.1.23-dev",
            notes = "Verified test offer", bytes = 4096, total = 4096, lastChecked = 100L,
        )
        val cached = checking.transferFailed(UpdateFailureCode.NETWORK, UpdatePhase.READY)
        assertEquals(checking.copy(phase = UpdatePhase.READY, errorRes = R.string.update_network_error), cached)
        assertFalse(cached.busy)
        val partial = checking.copy(phase = UpdatePhase.DOWNLOADING, bytes = 1024)
        assertEquals(
            partial.copy(phase = UpdatePhase.AVAILABLE, bytes = 0, errorRes = R.string.update_network_error),
            partial.transferFailed(UpdateFailureCode.TIMEOUT, UpdatePhase.AVAILABLE),
        )
        assertEquals(UpdatePhase.ERROR, checking.transferFailed(UpdateFailureCode.NETWORK).phase)
    }

    @Test fun verificationAndHttpFailuresKeepTheCachedActionsUnavailable() {
        val checking = UpdateUiState(phase = UpdatePhase.CHECKING, bytes = 1024, total = 1024)
        for (code in listOf(UpdateFailureCode.INVALID_METADATA, UpdateFailureCode.SIGNATURE,
            UpdateFailureCode.HASH, UpdateFailureCode.SIZE, UpdateFailureCode.TLS, UpdateFailureCode.HTTP, UpdateFailureCode.FILE)
        ) {
            val failed = checking.transferFailed(code, UpdatePhase.READY)
            assertEquals(code.name, UpdatePhase.ERROR, failed.phase)
            assertEquals(0L, failed.bytes)
            assertEquals(
                when (code) {
                    UpdateFailureCode.HTTP -> R.string.update_network_error
                    UpdateFailureCode.TLS -> R.string.update_tls_error
                    UpdateFailureCode.FILE -> R.string.update_file_error
                    else -> R.string.update_verification_error
                },
                failed.errorRes,
            )
        }
    }
}

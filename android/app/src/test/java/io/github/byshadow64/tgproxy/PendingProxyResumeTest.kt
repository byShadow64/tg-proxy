package io.github.byshadow64.tgproxy

import org.junit.Assert.*
import org.junit.Test

class PendingProxyResumeTest {
    private val pending = PendingProxyResume(session = 42, targetVersion = 29, boot = 3, createdAt = 1_000)

    @Test fun requiresTheInstalledTargetVersionAndTheOriginalBoot() {
        assertTrue(pending.matches(version = 29, currentBoot = 3, now = 1_100))
        assertFalse(pending.matches(version = 28, currentBoot = 3, now = 1_100))
        assertFalse(pending.matches(version = 30, currentBoot = 3, now = 1_100))
        assertFalse(pending.matches(version = 29, currentBoot = 4, now = 1_100))
        assertFalse(pending.copy(boot = -1).matches(version = 29, currentBoot = -1, now = 1_100))
    }

    @Test fun rejectsAbandonedExpiredOrInvalidRecords() {
        assertFalse(pending.matches(version = 29, currentBoot = 3, now = 999))
        assertFalse(pending.matches(version = 29, currentBoot = 3, now = 1_001 + PendingProxyResume.MAX_AGE_MS))
        assertFalse(pending.copy(session = -1).matches(version = 29, currentBoot = 3, now = 1_100))
    }
}

package io.github.byshadow64.tgproxy

import org.junit.Assert.*
import org.junit.Test

class NetworkWakePolicyTest {
    @Test fun onlyOffscreenQuietSocketsSampleLessOftenAndProgressRestoresLiveUpdates() {
        var now = 100L
        val policy = NetworkWakePolicy { now }
        fun interval() = policy.sampleIntervalMs(visible = false)
        assertEquals(60_000L, interval())
        assertEquals(1_000L, policy.sampleIntervalMs(visible = true))
        policy.clientReady(1)
        assertEquals(1_000L, interval())
        now += NetworkWakePolicy.SETUP_WINDOW_MS
        assertFalse(policy.update(1, 0, 0))
        assertEquals(2_000L, interval())
        assertEquals(1_000L, policy.sampleIntervalMs(visible = true))
        assertTrue(policy.update(1, 0, 8))
        assertEquals(1_000L, interval())
        now += NetworkWakePolicy.TRANSFER_WINDOW_MS
        assertFalse(policy.update(1, 0, 8))
        assertEquals(2_000L, interval())
        policy.clientReady(2)
        assertEquals(1_000L, interval())
        assertFalse(policy.update(0, 0, 8))
        assertEquals(60_000L, interval())
        policy.reset()
        assertEquals(60_000L, interval())
    }

    @Test fun eightHoursWithoutClientsUseOnlyHealthChecksAndNewTrafficIsImmediate() {
        var now = 0L
        val policy = NetworkWakePolicy { now }
        var checks = 0
        while (now < 8 * 60 * 60 * 1_000L) {
            assertFalse(policy.update(0, 0, 0))
            now += policy.sampleIntervalMs(false)
            checks++
        }
        assertEquals(480, checks)
        policy.clientReady(1)
        assertTrue(policy.update(1, 0, 0))
        assertEquals(1_000L, policy.sampleIntervalMs(false))
        assertFalse(policy.update(0, 0, 0))
        assertEquals(1_000L, policy.sampleIntervalMs(true))
    }

    @Test fun quietListenerAndExpiredQuietSocketNeverHoldCpuIndefinitely() {
        var now = 100L; val policy = NetworkWakePolicy { now }
        assertFalse(policy.update(0, 0, 0))
        policy.clientReady(1); assertTrue(policy.update(1, 0, 0))
        now += NetworkWakePolicy.SETUP_WINDOW_MS
        assertFalse(policy.update(1, 0, 0))
        repeat(100) { now += 1_000; assertFalse(policy.update(1, 0, 0)) }
    }
    @Test fun payloadProgressRenewsBoundedWindowAndStopClearsOldCounters() {
        var now = 1L; val policy = NetworkWakePolicy { now }
        policy.clientReady(1); assertTrue(policy.update(1, 4096, 0))
        now += 44_000; assertTrue(policy.update(1, 4096, 4096))
        now += 19_000; assertTrue(policy.update(1, 4096, 4096))
        now += 1_000; assertFalse(policy.update(1, 4096, 4096))
        policy.clientReady(2); assertTrue(policy.update(2, 64, 100))
        assertFalse(policy.update(0, 64, 100))
        policy.reset(); assertFalse(policy.update(0, 0, 0))
        policy.clientReady(1); assertTrue(policy.update(1, 0, 0))
    }

    @Test fun isolatedAcknowledgementsReleaseCpuButContinuousTrafficKeepsItAwake() {
        fun heldSeconds(step: Long, period: Int): Int {
            var now = 0L
            val policy = NetworkWakePolicy { now }
            policy.clientReady(1)
            return (0 until 3600).count {
                now = it * 1000L
                policy.update(1, 0, it / period * step)
            }
        }
        assertEquals(45, heldSeconds(0, 30))
        assertEquals(517, heldSeconds(4, 30))
        assertEquals(517, heldSeconds(64, 30))
        assertEquals(3600, heldSeconds(64, 3))
        assertEquals(3600, heldSeconds(65536, 15))
        assertEquals(2410, heldSeconds(65536, 30))
    }

    @Test fun rejectedConnectionsBesideAnIdleClientCannotExtendTheSetupWindow() {
        var now = 0L
        val policy = NetworkWakePolicy { now }
        assertTrue(policy.pendingClient(1))
        policy.clientReady(1)
        repeat(1_200) {
            now = it * 100L
            assertFalse(policy.pendingClient(2))
            assertEquals(now < 45_000L, policy.update(1, 0, 0))
        }
        policy.clientReady(2)
        assertTrue(policy.update(2, 0, 0))
        now += 44_999
        assertTrue(policy.update(2, 0, 0))
        now++
        assertFalse(policy.update(2, 0, 0))
    }

    @Test fun repeatedEmptyProbesAreBoundedButAValidClientNeverWaitsForCooldown() {
        var now = 0L
        val policy = NetworkWakePolicy { now }
        assertTrue(policy.pendingClient(1))
        now = 2_999L
        assertTrue(policy.update(1, 0, 0))
        now++
        assertFalse(policy.update(1, 0, 0))
        assertFalse(policy.update(0, 0, 0))
        repeat(400) {
            now += 100
            assertFalse(policy.pendingClient(1))
            assertFalse(policy.update(0, 0, 0))
        }
        policy.clientReady(1)
        assertTrue(policy.update(1, 0, 0))
        assertFalse(policy.update(0, 0, 0))
        policy.reset()
        assertTrue(policy.pendingClient(1))
    }
}

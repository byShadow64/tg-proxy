package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.ui.TrafficRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyTrafficSamplerTest {
    private var nowNanos = 0L
    private val sampler = ProxyTrafficSampler { nowNanos }

    @Test fun dividesTheSeparateCounterDeltasByActualElapsedTime() {
        assertTrue(sampler.sample(100, 100).isEmpty())
        nowNanos = 2_000_000_000L
        assertEquals(listOf(TrafficRate(150, 40)), sampler.sample(400, 180))
        nowNanos += 500_000_000L
        assertEquals(TrafficRate(40, 100), sampler.sample(420, 230).last())
    }

    @Test fun boundsHistoryAndAgesOutIdleWithoutMutatingOldSamples() {
        sampler.sample(0, 0)
        nowNanos += 1_000_000_000L
        val first = sampler.sample(100, 20)
        for (i in 2L..37L) {
            nowNanos += 1_000_000_000L
            assertEquals(minOf(i.toInt(), TRAFFIC_HISTORY_SIZE), sampler.sample(i * 100, i * 20).size)
        }
        nowNanos += 1_000_000_000L
        val idle = sampler.sample(3700, 740)
        assertEquals(TrafficRate(), idle.last())
        assertEquals(listOf(TrafficRate(100, 20)), first)
        repeat(TRAFFIC_HISTORY_SIZE - 1) {
            nowNanos += 1_000_000_000L
            val current = sampler.sample(3700, 740)
            if (it == TRAFFIC_HISTORY_SIZE - 2) assertTrue(current.isEmpty())
        }
    }

    @Test fun clearsTheHistoryOnCounterRollbackAndExplicitSessionReset() {
        sampler.sample(300, 400)
        nowNanos += 1_000_000_000L
        assertEquals(TrafficRate(5, 50), sampler.sample(305, 450).last())
        nowNanos += 1_000_000_000L
        assertTrue(sampler.sample(5, 500).isEmpty())
        nowNanos += 1_000_000_000L
        assertEquals(listOf(TrafficRate(5, 10)), sampler.sample(10, 510))
        sampler.reset()
        nowNanos += 1_000_000_000L
        assertTrue(sampler.sample(50, 550).isEmpty())
    }

    @Test fun duplicateTimestampDoesNotLoseBytesAndLongGapsDoNotDrawSpikes() {
        sampler.sample(0, 0)
        assertTrue(sampler.sample(40, 20).isEmpty())
        nowNanos = 1_000_000_000L
        assertEquals(listOf(TrafficRate(80, 40)), sampler.sample(80, 40))
        nowNanos = 7_000_000_000L
        assertTrue(sampler.sample(1000, 500).isEmpty())
        nowNanos = 8_000_000_000L
        assertEquals(listOf(TrafficRate(200, 150)), sampler.sample(1200, 650))
    }
}

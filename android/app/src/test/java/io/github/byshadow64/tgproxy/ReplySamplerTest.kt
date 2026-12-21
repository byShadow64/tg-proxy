package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineState
import io.github.byshadow64.tgproxy.core.EngineStats
import io.github.byshadow64.tgproxy.core.RouteKind
import io.github.byshadow64.tgproxy.core.RouteReplies
import io.github.byshadow64.tgproxy.ui.ConnectionQuality
import org.junit.Assert.*
import org.junit.Test

class ReplySamplerTest {
    @Test fun nativeAckCannotEndWaitingOrHideRecoveryOnANewNetwork() {
        val baseline = connected.copy(bytesDown = 108, nativeReplyBytes = 100)
        val sampler = ReplySampler(baseline) { now }
        val ack = baseline.copy(totalConnections = 2, directConnections = 2, bytesUp = 100, bytesDown = 112)
        assertTrue(sampler.sample(ack).waitingForReply)
        now += 6_200
        assertTrue(sampler.sample(ack).firstReplyDelayed)
        assertEquals(0L, sampler.sample(ack.copy(bytesDown = 192, nativeReplyBytes = 180)).lastReplyAgeSeconds)
    }

    private var now = 0L
    private val listener = EngineStats(state = EngineState.RUNNING, port = 1443)
    private val connected = listener.copy(totalConnections = 1, activeConnections = 1, directConnections = 1)

    @Test fun listenerAndHandshakeAreNotRepliesAndUploadAloneOnlyWaits() {
        val sampler = ReplySampler { now }
        assertEquals(ConnectionQuality(), sampler.sample(listener))
        assertEquals(ConnectionQuality(), sampler.sample(connected))
        val request = connected.copy(bytesUp = 100)
        assertEquals(ConnectionQuality(waitingForReply = true), sampler.sample(request))
        assertEquals(ConnectionQuality(), sampler.sample(request.copy(activeConnections = 0)))
        assertEquals(ConnectionQuality(), sampler.sample(request.copy(totalConnections = 2)))
    }

    @Test fun idleAndSleepPreserveReplyAgeUntilActualDownloadOrNewListener() {
        val sampler = ReplySampler { now }
        val reply = connected.copy(bytesDown = 40)
        assertEquals(0L, sampler.sample(reply).lastReplyAgeSeconds)
        now += 28_800_000L
        assertEquals(28_800L, sampler.sample(reply.copy(activeConnections = 0)).lastReplyAgeSeconds)
        assertEquals(28_800L, sampler.sample(reply.copy(bytesUp = 99)).lastReplyAgeSeconds)
        assertEquals(0L, sampler.sample(reply.copy(bytesDown = 41)).lastReplyAgeSeconds)
        assertEquals(ConnectionQuality(), ReplySampler { now }.sample(listener))
    }

    @Test fun delayedFirstReplyRequiresActiveUploadAndClearsOnReplyOrNetworkChange() {
        val sampler = ReplySampler { now }
        val request = connected.copy(bytesUp = 100)
        assertFalse(sampler.sample(connected).firstReplyDelayed)
        now = 50_000L
        assertFalse(sampler.sample(request).firstReplyDelayed)
        now += 4_999L
        assertFalse(sampler.sample(request).firstReplyDelayed)
        now += 1
        assertTrue(sampler.sample(request).firstReplyDelayed)
        assertFalse(ReplySampler(request) { now }.sample(request).firstReplyDelayed)
        assertFalse(sampler.sample(request.copy(bytesDown = 32)).firstReplyDelayed)
    }

    @Test fun nativeNetworkReplacementIgnoresCumulativeTotalsAndLateOldTraffic() {
        val old = connected.copy(bytesDown = 100, bytesUp = 20)
        val sampler = ReplySampler(old) { now }
        assertEquals(ConnectionQuality(), sampler.sample(old))
        val late = old.copy(bytesDown = 120)
        assertEquals(ConnectionQuality(), sampler.sample(late))
        val client = late.copy(totalConnections = 2)
        assertEquals(ConnectionQuality(), sampler.sample(client))
        val relay = client.copy(relayConnections = 1)
        assertEquals(ConnectionQuality(), sampler.sample(relay))
        val reply = sampler.sample(relay.copy(bytesDown = 150))
        assertEquals(ConnectionQuality(lastReplyAgeSeconds = 0), reply)
        assertNull(reply.chatRoute)
        assertNull(reply.mediaRoute)
    }

    @Test fun afterAMinuteIdleAgeChangesOnlyWhenDisplayedTextWillChange() {
        val sampler = ReplySampler { now }
        val reply = connected.copy(bytesDown = 24)
        sampler.sample(reply)
        now = 60_000
        val minute = sampler.sample(reply)
        now = 119_999
        assertEquals(minute, sampler.sample(reply))
        now = 120_000
        assertEquals(120L, sampler.sample(reply).lastReplyAgeSeconds)
    }

    @Test fun kotlinUsesOnlySubstantiveCurrentNetworkBytesAndKnownRoutes() {
        val baseline = connected.copy(bytesDown = 100, replies = RouteReplies(0, null, null))
        val sampler = ReplySampler(baseline) { now }
        assertEquals(ConnectionQuality(), sampler.sample(baseline.copy(bytesDown = 104)))
        val chat = baseline.copy(replies = RouteReplies(32, RouteKind.HELPER_TLS, null))
        assertEquals(RouteKind.HELPER_TLS, sampler.sample(chat).chatRoute)
        now += 30_000L
        assertEquals(30L, sampler.sample(chat.copy(bytesDown = 108)).lastReplyAgeSeconds)
        val both = chat.copy(replies = RouteReplies(100, RouteKind.HELPER_TLS, RouteKind.HELPER_TLS))
        assertEquals(ConnectionQuality(false, 0, RouteKind.HELPER_TLS, RouteKind.HELPER_TLS), sampler.sample(both))
    }
}

package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.LocalConnectionCheck.Result.*
import io.github.byshadow64.tgproxy.ui.ConnectionCheck
import org.junit.Assert.*
import org.junit.Test

class ConnectionCheckTest {
    @Test fun noSuccessForPartialConnectivityOrCancelledChecks() {
        for (helperOnly in listOf(true, false)) {
            fun status(chat: io.github.byshadow64.tgproxy.core.LocalConnectionCheck.Result,
                       media: io.github.byshadow64.tgproxy.core.LocalConnectionCheck.Result) =
                ConnectionCheck.result(chat, media, helperOnly)
            assertEquals(ConnectionCheck.PASSED, status(REPLY, REPLY))
            assertEquals(ConnectionCheck.LOCAL, status(LOCAL_UNAVAILABLE, NO_REPLY))
            assertEquals(ConnectionCheck.CHAT_FAILED, status(NO_REPLY, REPLY))
            assertEquals(ConnectionCheck.MEDIA_FAILED, status(REPLY, NO_REPLY))
            assertEquals(if (helperOnly) ConnectionCheck.HELPER else ConnectionCheck.NO_REPLY, status(NO_REPLY, NO_REPLY))
            assertNull(status(CANCELLED, REPLY))
            assertNull(status(NO_REPLY, CANCELLED))
        }
    }
}

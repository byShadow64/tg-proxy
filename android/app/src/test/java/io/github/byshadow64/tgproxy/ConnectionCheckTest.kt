package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.LocalConnectionCheck.Result.*
import io.github.byshadow64.tgproxy.ui.ConnectionCheck
import org.junit.Assert.*
import org.junit.Test

class ConnectionCheckTest {
    @Test fun helperStagesRequireAgreementFromBothProbesAndHelperOnlyMode() {
        for ((failure, result) in listOf(HELPER_CONNECT to ConnectionCheck.HELPER_CONNECT,
            HELPER_TLS to ConnectionCheck.HELPER_TLS, HELPER_ACCESS to ConnectionCheck.HELPER_ACCESS)) {
            assertEquals(result, ConnectionCheck.result(failure, failure, true))
            assertEquals(ConnectionCheck.HELPER, ConnectionCheck.result(failure, NO_REPLY, true))
            assertEquals(ConnectionCheck.NO_REPLY, ConnectionCheck.result(failure, failure, false))
            assertEquals(ConnectionCheck.MEDIA_FAILED, ConnectionCheck.result(REPLY, failure, true))
            assertEquals(ConnectionCheck.CHAT_FAILED, ConnectionCheck.result(failure, REPLY, true))
            assertNull(ConnectionCheck.result(failure, CANCELLED, true))
        }
        assertEquals(ConnectionCheck.HELPER, ConnectionCheck.result(HELPER_CONNECT, HELPER_TLS, true))
    }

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

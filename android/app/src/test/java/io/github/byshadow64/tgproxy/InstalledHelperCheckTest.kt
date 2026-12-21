package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.*
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException

class InstalledHelperCheckTest {
    private val receipt = SshInstallResult("192.0.2.10", 8444, "11".repeat(32), "fixture")
    private val check = InstalledHelperCheck(receipt)
    private fun lease(port: Int = receipt.port) = RegisteredHelperLease(
        receipt.host, port, receipt.fingerprintHex, "test-only", 100, 200, receipt.helperId,
    )

    @Test fun closedDataPortDoesNotReplaceProfileAndCanBeRetriedWithoutSsh() {
        val original = AppSettings(2222, "12".repeat(16))
        var saved = original
        var leases = 0
        var probes = 0
        fun verify() {
            val result = check.verify({ host ->
                assertEquals(receipt.host, host)
                leases++
                lease()
            }, { false }) { verified, _ ->
                assertEquals(receipt.port, verified.port)
                if (++probes == 1) throw ConnectException()
            }
            saved = original.withRegisteredHelper(result)
        }
        assertThrows(ConnectException::class.java) { verify() }
        assertSame(original, saved)
        verify()
        assertEquals(2, probes)
        assertEquals(2, leases)
        assertTrue(saved.helperEnabled)
        assertEquals(receipt.host, saved.helperHost)
        assertEquals(original.port, saved.port)
        assertEquals(original.secretHex, saved.secretHex)
    }

    @Test fun invalidLeaseOrCancelledProbeCannotReachProfileCommit() {
        assertEquals(SshFailureCode.UNVERIFIED_RESULT, assertThrows(SshException::class.java) {
            check.verify({ lease(receipt.port + 1) }, { false }) { _, _ -> fail() }
        }.code)
        var cancelled = false
        assertEquals(SshFailureCode.CANCELLED, assertThrows(SshException::class.java) {
            check.verify({ lease() }, { cancelled }) { _, stop ->
                assertFalse(stop())
                cancelled = true
                assertTrue(stop())
            }
        }.code)
    }
}

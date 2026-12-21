package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.*

/** Recheck the public installation receipt without retaining a lease or SSH credentials. */
internal class InstalledHelperCheck(private val receipt: SshInstallResult) {
    fun verify(
        lease: (String) -> RegisteredHelperLease,
        cancelled: () -> Boolean,
        probe: (RegisteredHelperLease, () -> Boolean) -> Unit = { verified, stop ->
            // Probe exactly the endpoint matched below. A rotated lease requires a new check.
            val settings = verified.settings()
            SavedHelperProbe.verifyTelegram(HelperConnectionProvider { settings }, settings, stop)
        },
    ): RegisteredHelperLease {
        fun checkActive() {
            if (cancelled()) throw SshException(SshFailureCode.CANCELLED)
        }
        checkActive()
        val verified = lease(receipt.host)
        checkActive()
        if (receipt.host != verified.ip || receipt.port != verified.port ||
            receipt.fingerprintHex != verified.fingerprintHex || receipt.helperId != verified.helperId) {
            throw SshException(SshFailureCode.UNVERIFIED_RESULT)
        }
        probe(verified, cancelled)
        checkActive()
        return verified
    }
}

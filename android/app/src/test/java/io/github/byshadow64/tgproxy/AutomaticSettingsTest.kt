package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.HelperConnectionProvider
import io.github.byshadow64.tgproxy.core.NetworkClass
import io.github.byshadow64.tgproxy.core.RegisteredHelperLease
import io.github.byshadow64.tgproxy.core.RegistryException
import io.github.byshadow64.tgproxy.core.RegistryFailureCode
import io.github.byshadow64.tgproxy.ui.SettingsFields
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import javax.crypto.KeyGenerator

class AutomaticSettingsTest {
    private val secret = "31".repeat(16)
    private val primary = "192.0.2.10"
    private val reserve = "192.0.2.11"
    private val pin = "bd".repeat(32)
    private val token = "TGL1." + "t".repeat(64)
    private val original = AppSettings(4555, secret, true, primary, 8444, "ac".repeat(32), "", true)
    private val draft = original.ui().copy(automaticHelper = true, backupHelperHost = reserve)

    private fun lease(ip: String, port: Int = 8944, fingerprint: String = pin) =
        RegisteredHelperLease(ip, port, fingerprint, token, 100, 700, "fixture")
    private fun configured() = SettingsValidation.forSave(draft, original) { lease(it) }.settings!!
    private fun offline(ip: String): Nothing = error("Unexpected registry request for $ip")

    @Test fun existingProfileStaysManualAndReturnsToOriginalEncodingAfterOptOut() {
        val bytes = SettingsCodec.encode(original)
        assertEquals(0x54475032, ByteBuffer.wrap(bytes).int)
        val restored = SettingsCodec.decode(bytes)
        assertFalse(restored.automaticHelper)
        assertNull(restored.backup)
        assertEquals(original.ui(), restored.ui())
        val auto = SettingsValidation.forSave(restored.ui().copy(automaticHelper = true), restored, ::offline).settings!!
        val saved = SettingsCodec.encode(auto)
        assertEquals(0x54475035, ByteBuffer.wrap(saved).int)
        assertFalse(SettingsCodec.requiresMigration(saved))
        val enabled = SettingsCodec.decode(saved)
        assertTrue(enabled.automaticHelper)
        assertNull(enabled.backup)
        assertEquals(secret, enabled.secretHex)
        assertNotEquals(restored.ui(), enabled.ui())
        val manual = SettingsValidation.forSave(enabled.ui().copy(automaticHelper = false), enabled, ::offline).settings!!
        assertArrayEquals(bytes, SettingsCodec.encode(manual))
    }

    @Test fun saveVerifiesOnlyAChangedBackupAndNeverPersistsItsLease() {
        val ui = draft.copy(backupHelperHost = " 2001:0db8::11 ")
        assertNull(SettingsValidation.parse(ui, original).settings)
        val requests = mutableListOf<String>()
        val saved = SettingsValidation.forSave(ui, original) {
            requests += it
            lease(it)
        }.settings!!
        assertEquals(listOf("2001:db8::11"), requests)
        val bytes = SettingsCodec.encode(saved)
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(token))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encrypted = SettingsEncryption.encrypt(bytes, key)
        val restored = SettingsCodec.decode(SettingsEncryption.decrypt(encrypted, key))
        assertEquals(secret, restored.secretHex)
        assertEquals(primary, restored.helperHost)
        assertEquals("", restored.helperToken)
        assertEquals(saved.ui(), restored.ui())
        val backup = restored.backup!!
        assertEquals(requests.single(), backup.host)
        assertEquals(8944, backup.port)
        assertEquals(pin, backup.pin)
        val again = SettingsValidation.forSave(restored.ui(), restored, ::offline).settings!!
        assertArrayEquals(bytes, SettingsCodec.encode(again))
        for (text in listOf(again, again.ui(), again.backup, again.engine(), again.engine().backupHelper).map { it.toString() }) {
            for (sensitive in listOf(secret, token, pin, primary, backup.host)) assertFalse(text.contains(sensitive))
        }
        val removed = SettingsValidation.forSave(restored.ui().copy(backupHelperHost = "  "), restored, ::offline).settings!!
        assertNull(removed.backup)
        assertTrue(removed.automaticHelper)
        assertNotEquals(removed.ui(), restored.ui())
    }

    @Test fun invalidChangesAreRejectedBeforeAnyLookup() {
        for (host in listOf(primary, "https://example.invalid", "helper.invalid", "192.0.2.1:22", "0.0.0.0", "224.1.1.1")) {
            val result = SettingsValidation.forSave(draft.copy(backupHelperHost = host), original, ::offline)
            assertNull(result.settings)
            assertEquals("backup", result.errors[SettingsFields.BACKUP_HOST])
        }
        for (ui in listOf(
            draft.copy(automaticHelper = false),
            draft.copy(helperEnabled = false, automaticHelper = true),
            draft.copy(helperEnabled = false, automaticHelper = true, backupHelperHost = ""),
            draft.copy(helperRegistryManaged = false, helperToken = "x".repeat(32)),
            draft.copy(helperToken = token),
            draft.copy(localPort = "0"),
        )) {
            assertNull(SettingsValidation.forSave(ui, original, ::offline).settings)
        }
    }

    @Test fun failedOrMismatchedBackupLeavesTheSavedProfileUntouched() {
        val previous = configured()
        val snapshot = SettingsCodec.encode(previous)
        val ip = "192.0.2.15"
        val change = previous.ui().copy(backupHelperHost = ip)
        for (bad in listOf(lease(reserve), lease(ip, 0), lease(ip, 65536), lease(ip, fingerprint = "bad"))) {
            assertNull(SettingsValidation.forSave(change, previous) { bad }.settings)
        }
        assertThrows(RegistryException::class.java) {
            SettingsValidation.forSave(change, previous) { throw RegistryException(RegistryFailureCode.TIMEOUT) }
        }
        assertArrayEquals(snapshot, SettingsCodec.encode(previous))
    }

    @Test fun dormantBackupDoesNotActivateInManualOrDirectMode() {
        val saved = configured()
        val provider = HelperConnectionProvider { error("No registry calls during engine configuration") }
        val active = saved.engine(provider) { NetworkClass.CELLULAR }
        assertTrue(active.automaticHelper)
        assertEquals(NetworkClass.CELLULAR, active.networkClass())
        assertEquals(reserve, active.backupHelper!!.host)
        assertEquals("", active.backupHelper!!.token)
        assertSame(provider, active.backupHelperProvider)
        for (ui in listOf(saved.ui().copy(helperEnabled = false), saved.ui().copy(automaticHelper = false))) {
            val fixed = SettingsValidation.forSave(ui, saved, ::offline).settings!!
            val restored = SettingsCodec.decode(SettingsCodec.encode(fixed))
            assertEquals(reserve, restored.backup!!.host)
            val config = restored.engine(provider)
            assertEquals(ui.helperEnabled, config.helper != null)
            assertFalse(config.automaticHelper)
            assertNull(config.backupHelper)
            assertNull(config.backupHelperProvider)
        }
    }

    @Test fun signedRenewalPreservesBackupButEnrollingANewPrimaryClearsIt() {
        val saved = configured()
        val renewed = saved.withRegisteredHelper(lease(primary))
        assertTrue(renewed.automaticHelper)
        assertEquals(reserve, renewed.backup!!.host)
        assertEquals(pin, renewed.helperFingerprint)
        assertEquals("", renewed.helperToken)
        val replaced = saved.withRegisteredHelper(lease(reserve))
        assertEquals(reserve, replaced.helperHost)
        assertNull(replaced.backup)
        assertFalse(replaced.automaticHelper)
        assertEquals(secret, replaced.secretHex)
        assertEquals(original.port, replaced.port)
    }

    @Test fun invalidRoutingRecordsCannotSilentlyDowngradeToDirect() {
        val prefix = SettingsCodec.encode(original).also { ByteBuffer.wrap(it).putInt(0x54475035) }
        fun record(auto: Int = 1, backup: Int = 1, host: String = reserve, port: Int = 8944): ByteArray =
            ByteArrayOutputStream().also { bytes ->
                DataOutputStream(bytes).use { out ->
                    out.write(prefix)
                    out.writeByte(auto)
                    out.writeByte(backup)
                    if (backup == 1) { out.writeUTF(host); out.writeInt(port); out.writeUTF(pin) }
                }
            }.toByteArray()
        val valid = record()
        assertArrayEquals(SettingsCodec.encode(configured()), valid)
        for (bad in listOf(record(auto = 2), record(backup = 2), record(0, 0), record(host = primary),
            record(host = "helper.invalid"), record(port = 0), valid + byteArrayOf(1))) {
            assertThrows(IllegalArgumentException::class.java) { SettingsCodec.decode(bad) }
        }
        for (length in prefix.size until valid.size) {
            assertThrows(Exception::class.java) { SettingsCodec.decode(valid.copyOf(length)) }
        }
    }
}

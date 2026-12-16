package io.github.byshadow64.tgproxy

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class LegacySettingsMigrationTest {
    private val secret = "43".repeat(16)
    private val fingerprint = "ab".repeat(32)
    private val host = "192.0.2.10"

    private fun record(enabled: Int, managed: Boolean = true, token: String = "",
                       oldPort: Int = 3128, oldAddress: String = "10.0.2.2"): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(0x54475033)
                out.writeInt(4567)
                out.writeUTF(secret)
                out.writeByte(enabled)
                out.writeUTF(host)
                out.writeInt(8444)
                out.writeUTF(fingerprint)
                out.writeUTF(token)
                out.writeBoolean(managed)
                out.writeUTF(oldAddress)
                out.writeInt(oldPort)
            }
        }.toByteArray()

    @Test fun v3ConvertsToStandardProfileAndKeepsHelperChoice() {
        for (enabled in listOf(0, 1)) {
            val old = record(enabled)
            assertTrue(SettingsCodec.requiresMigration(old))
            val decoded = SettingsCodec.decode(old)
            val normalized = SettingsCodec.encode(decoded)
            val expected = AppSettings(4567, secret, enabled == 1, host, 8444, fingerprint, "", true)
            assertArrayEquals(SettingsCodec.encode(expected), normalized)
            assertFalse(SettingsCodec.requiresMigration(normalized))
            assertArrayEquals(normalized, SettingsCodec.encode(SettingsCodec.decode(normalized)))
            assertEquals(enabled == 1, decoded.engine().helper != null)
        }
    }

    @Test fun v3RejectsIncompleteRecordsAndConflictingAuthentication() {
        val valid = record(1)
        val invalid = listOf(record(2), record(0, managed = false), record(1, token = "unexpected"),
            record(0, oldPort = 0), record(1, oldPort = 65536), record(0, oldAddress = ""),
            record(1, oldAddress = "a".repeat(254)), valid + byteArrayOf(1))
        for (broken in invalid) assertThrows(IllegalArgumentException::class.java) { SettingsCodec.decode(broken) }
        for (length in 0 until valid.size) {
            assertThrows(Exception::class.java) { SettingsCodec.decode(valid.copyOf(length)) }
        }
    }
}

package io.github.byshadow64.tgproxy

import io.github.byshadow64.tgproxy.core.EngineConfig
import io.github.byshadow64.tgproxy.core.HelperSettings
import io.github.byshadow64.tgproxy.core.HelperConnectionProvider
import io.github.byshadow64.tgproxy.core.HelperRegistryClient
import io.github.byshadow64.tgproxy.core.NetworkClass
import io.github.byshadow64.tgproxy.core.RegisteredHelperLease
import io.github.byshadow64.tgproxy.ui.ProxySettingsUi
import io.github.byshadow64.tgproxy.ui.SettingsFields
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.IDN
import java.net.URI
import java.security.SecureRandom
import java.util.Locale

/** A registry-signed endpoint. Bearer credentials are acquired in memory at connection time. */
class BackupHelper(val host: String, val port: Int, val pin: String) {
    override fun toString() = "BackupHelper(<private>)"
    fun validFor(primary: String): Boolean = host != primary && port in 1..65535 &&
        pin.matches(Regex("[0-9a-f]{64}")) &&
        runCatching { HelperRegistryClient.numericIp(host) == host }.getOrDefault(false)
}

class AppSettings(
    val port: Int = 1443,
    val secretHex: String,
    val helperEnabled: Boolean = false,
    val helperHost: String = "",
    val helperPort: Int = 8444,
    val helperFingerprint: String = "",
    val helperToken: String = "",
    val helperRegistryManaged: Boolean = false,
    val automaticHelper: Boolean = false,
    val backup: BackupHelper? = null,
) {
    override fun toString() = "AppSettings(<private>)"
    fun ui() = ProxySettingsUi(port.toString(), helperEnabled, helperHost, helperPort.toString(), helperFingerprint,
        helperToken, helperRegistryManaged, automaticHelper, backup?.host.orEmpty())
    fun engine(backupProvider: HelperConnectionProvider? = null, networkClass: () -> NetworkClass = { NetworkClass.UNKNOWN }) =
        EngineConfig(port, secretHex, if (helperEnabled) HelperSettings(helperHost, helperPort, helperFingerprint, helperToken) else null,
            automaticHelper = automaticHelper,
            backupHelper = backup?.takeIf { automaticHelper }?.let { HelperSettings(it.host, it.port, it.pin, "") },
            backupHelperProvider = if (automaticHelper && backup != null) backupProvider else null,
            networkClass = networkClass)

    fun withRegisteredHelper(lease: RegisteredHelperLease): AppSettings {
        val same = helperRegistryManaged && helperHost == lease.ip
        return AppSettings(port, secretHex, true, lease.ip, lease.port, lease.fingerprintHex, "", true,
            automaticHelper = same && automaticHelper, backup = backup?.takeIf { same })
    }
    companion object {
        fun fresh(): AppSettings {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return AppSettings(secretHex = bytes.joinToString("") { "%02x".format(it.toInt() and 255) })
        }
    }
}

data class ValidationResult(val settings: AppSettings?, val errors: Map<String, String>)

object SettingsValidation {
    /** Resolve a changed backup only on explicit Save, never while editing, decoding or restoring. */
    internal fun forSave(ui: ProxySettingsUi, previous: AppSettings, verify: (String) -> RegisteredHelperLease): ValidationResult {
        if (ui.automaticHelper && !ui.helperEnabled) return ValidationResult(null, mapOf(SettingsFields.HELPER_HOST to "host"))
        val host = ui.backupHelperHost.trim()
        if (host.isEmpty() || host == previous.backup?.host) return parse(ui.copy(backupHelperHost = host), previous)
        val primary = parse(ui.copy(backupHelperHost = ""), previous)
        if (primary.settings == null) return primary
        val invalid = ValidationResult(null, mapOf(SettingsFields.BACKUP_HOST to "backup"))
        if (!ui.automaticHelper || !ui.helperRegistryManaged) return invalid
        val ip = runCatching { HelperRegistryClient.numericIp(host) }.getOrNull() ?: return invalid
        if (ip == primary.settings.helperHost) return invalid
        val verified = verify(ip)
        if (verified.ip != ip) return invalid
        return parse(ui.copy(backupHelperHost = ip), previous, BackupHelper(ip, verified.port, verified.fingerprintHex))
    }

    private fun validHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253 || host.any { it.isWhitespace() || it.code < 32 } || host.any { it in "/\\@?#%[]" }) return false
        if (':' in host) return try { URI("https://[$host]").host != null } catch (_: Exception) { false }
        return try {
            val ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
            ascii.split('.').all { it.isNotEmpty() && it.length <= 63 && !it.startsWith('-') && !it.endsWith('-') }
        } catch (_: IllegalArgumentException) { false }
    }
    fun parse(ui: ProxySettingsUi, previous: AppSettings, verifiedBackup: BackupHelper? = previous.backup): ValidationResult {
        val errors = linkedMapOf<String, String>()
        val port = ui.localPort.toIntOrNull()
        if (port == null || port !in 1024..65535) errors[SettingsFields.LOCAL_PORT] = "port"
        val host = ui.helperHost.trim()
        val hp = ui.helperPort.toIntOrNull()
        val pin = ui.helperCertificateSha256.replace(":", "").replace(" ", "").lowercase(Locale.ROOT)
        val validAddress = if (ui.helperRegistryManaged) try { io.github.byshadow64.tgproxy.core.HelperRegistryClient.numericIp(host) == host } catch (_: Exception) { false } else validHost(host)
        if (host.length > 253 || (ui.helperEnabled && !validAddress)) errors[SettingsFields.HELPER_HOST] = "host"
        if (ui.helperEnabled && (hp == null || hp !in 1..65535)) errors[SettingsFields.HELPER_PORT] = "port"
        if (pin.length > 128 || (ui.helperEnabled && !pin.matches(Regex("[0-9a-f]{64}")))) errors[SettingsFields.HELPER_CERTIFICATE_SHA256] = "pin"
        val tokenBytes = ui.helperToken.toByteArray(Charsets.UTF_8).size
        if (ui.helperRegistryManaged) {
            // A short-lived registry bearer lease belongs only in process memory, never in saved settings.
            if (ui.helperToken.isNotEmpty()) errors[SettingsFields.HELPER_TOKEN] = "token"
        } else if (tokenBytes > 512 || ui.helperToken.any { it.code < 32 || it.code == 127 } || (ui.helperEnabled && tokenBytes < 32)) errors[SettingsFields.HELPER_TOKEN] = "token"
        if (ui.automaticHelper && !ui.helperEnabled) errors[SettingsFields.HELPER_HOST] = "host"
        val backup = verifiedBackup?.takeIf { ui.backupHelperHost.isNotBlank() }
        if (ui.backupHelperHost.isNotEmpty() && (!ui.helperRegistryManaged || !validAddress ||
                backup == null || backup.host != ui.backupHelperHost.trim() || !backup.validFor(host))) {
            errors[SettingsFields.BACKUP_HOST] = "backup"
        }
        if (errors.isNotEmpty()) return ValidationResult(null, errors)
        return ValidationResult(AppSettings(port!!, previous.secretHex, ui.helperEnabled, host,
            hp?.takeIf { it in 1..65535 } ?: previous.helperPort, pin, ui.helperToken, ui.helperRegistryManaged,
            ui.automaticHelper, backup), emptyMap())
    }
    fun isValid(settings: AppSettings): Boolean = settings.secretHex.matches(Regex("[0-9a-f]{32}")) && parse(settings.ui(), settings).settings != null
}

/** Versioned bounded binary payload; the entire payload is encrypted before persistence. */
object SettingsCodec {
    private const val MAGIC_V1 = 0x54475031
    private const val MAGIC = 0x54475032
    private const val LEGACY_V3 = 0x54475033
    private const val ROUTING_V5 = 0x54475035

    internal fun requiresMigration(bytes: ByteArray) = bytes.size >= 4 &&
        java.nio.ByteBuffer.wrap(bytes).int == LEGACY_V3

    fun encode(s: AppSettings): ByteArray {
        require(SettingsValidation.isValid(s))
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                val routing = s.automaticHelper || s.backup != null
                out.writeInt(if (routing) ROUTING_V5 else MAGIC); out.writeInt(s.port); out.writeUTF(s.secretHex)
                out.writeBoolean(s.helperEnabled); out.writeUTF(s.helperHost); out.writeInt(s.helperPort)
                out.writeUTF(s.helperFingerprint); out.writeUTF(s.helperToken)
                out.writeBoolean(s.helperRegistryManaged)
                if (routing) {
                    out.writeBoolean(s.automaticHelper)
                    out.writeBoolean(s.backup != null)
                    s.backup?.let { out.writeUTF(it.host); out.writeInt(it.port); out.writeUTF(it.pin) }
                }
            }
        }.toByteArray()
    }
    fun decode(bytes: ByteArray): AppSettings {
        require(bytes.size in 16..8192)
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            require(magic == MAGIC || magic == MAGIC_V1 || magic == LEGACY_V3 || magic == ROUTING_V5)
            val port = input.readInt(); val secret = input.readUTF(); val enabled = input.readUnsignedByte().also { require(it in 0..1) } == 1
            val host = input.readUTF(); val helperPort = input.readInt(); val pin = input.readUTF(); val token = input.readUTF()
            val managed = magic != MAGIC_V1 && input.readUnsignedByte().also { require(it in 0..1) } == 1
            if (magic == LEGACY_V3) {
                // Dev 0.1.40 appended an HTTP endpoint. Consume it only to validate the record.
                require(managed && token.isEmpty())
                require(input.readUTF().length in 1..253 && input.readInt() in 1..65535)
                require(io.github.byshadow64.tgproxy.core.HelperRegistryClient.numericIp(host) == host)
                require(helperPort in 1..65535 && pin.matches(Regex("[0-9a-f]{64}")))
            }
            val auto = magic == ROUTING_V5 && input.readUnsignedByte().also { require(it in 0..1) } == 1
            val backup = if (magic == ROUTING_V5 && input.readUnsignedByte().also { require(it in 0..1) } == 1)
                BackupHelper(input.readUTF(), input.readInt(), input.readUTF()) else null
            require(magic != ROUTING_V5 || auto || backup != null)
            require(backup == null || backup.validFor(host))
            val s = AppSettings(port, secret, enabled, host, helperPort, pin, token, managed, auto, backup)
            require(input.available() == 0 && SettingsValidation.isValid(s))
            s
        }
    }
}

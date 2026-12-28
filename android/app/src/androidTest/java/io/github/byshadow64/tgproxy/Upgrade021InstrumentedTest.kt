package io.github.byshadow64.tgproxy

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.ThemeMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.SecretKey

/** Verify signed in-place upgrades preserve the profile and key. Only the opt-in TGP3 case rewrites ciphertext. */
@RunWith(AndroidJUnit4::class)
class Upgrade021InstrumentedTest {
    private data class Baseline(val id: String, val code: Long, val name: String, val nextName: String,
                                val sha256: String, val nextCode: Long = code + 1)
    private val args get() = InstrumentationRegistry.getArguments()
    private val release get() = when {
        args.containsKey("stableToDev054Phase") -> Baseline(
            "stableToDev054", 71L, "1.1.14", "0.1.54-dev",
            "65f44a649ab097f584c6115946cc00d25108b0c7858c511688d7f5a24ce2c09f",
        )
        args.containsKey("upgrade054Phase") -> Baseline(
            "upgrade054", 70L, "0.1.53-dev", "0.1.54-dev",
            "d73351419b4701998ab520f593dbe6c564f6b16d9966740856e2f1e9acf8167d", nextCode = 72,
        )
        args.containsKey("stableToDev053Phase") -> Baseline(
            "stableToDev053", 69L, "1.1.13", "0.1.53-dev",
            "81d1adb71c227ca1a03988d071c53e259e6b9b7ec66ae3b8e1389f677a503088",
        )
        args.containsKey("upgrade053Phase") -> Baseline(
            "upgrade053", 68L, "0.1.52-dev", "0.1.53-dev",
            "7ebe5211e9a0c0f6a451c3021b8c9dd431dcad5011e6b88d2fd88eb30f57718a", nextCode = 70,
        )
        args.containsKey("stableToDev052Phase") -> Baseline(
            "stableToDev052", 67L, "1.1.12", "0.1.52-dev",
            "76c4474deaac2bc2c81acc6317b9ca4960188b32013e5ca67a2870839613c9db",
        )
        args.containsKey("upgrade052Phase") -> Baseline(
            "upgrade052", 66L, "0.1.51-dev", "0.1.52-dev",
            "190f9430ce9c1f692a5540547f412aa27e77447af16198e3003fcb5a595ddd5f", nextCode = 68,
        )
        args.containsKey("stableToDev051Phase") -> Baseline(
            "stableToDev051", 65L, "1.1.11", "0.1.51-dev",
            "bf1e4f66547ed6e5f7ad12c97aa8bc09b612db4643d10b459c0445e328fdac9d",
        )
        args.containsKey("upgrade051Phase") -> Baseline(
            "upgrade051", 64L, "0.1.50-dev", "0.1.51-dev",
            "c399bc41a1371f1e3b56f9fb557b4f719a2d5ec9bca5d1f4f3167cca5d0153ba", nextCode = 66,
        )
        args.containsKey("stableToDev050Phase") -> Baseline(
            "stableToDev050", 63L, "1.1.10", "0.1.50-dev",
            "1825c57bd2eb31aff6c5f825d180169ffee215481ddee32d1a95c7dd68b90537",
        )
        args.containsKey("upgrade050Phase") -> Baseline(
            "upgrade050", 62L, "0.1.49-dev", "0.1.50-dev",
            "a5432eccd85d8306556f13d7aa6c242fc0406f901ee1a4f19b87da61edfa41d0", nextCode = 64,
        )
        args.containsKey("stable1114Phase") -> Baseline(
            "stable1114", 69L, "1.1.13", "1.1.14",
            "81d1adb71c227ca1a03988d071c53e259e6b9b7ec66ae3b8e1389f677a503088", nextCode = 71,
        )
        args.containsKey("devToStable1114Phase") -> Baseline(
            "devToStable1114", 70L, "0.1.53-dev", "1.1.14",
            "d73351419b4701998ab520f593dbe6c564f6b16d9966740856e2f1e9acf8167d",
        )
        args.containsKey("stable1113Phase") -> Baseline(
            "stable1113", 67L, "1.1.12", "1.1.13",
            "76c4474deaac2bc2c81acc6317b9ca4960188b32013e5ca67a2870839613c9db", nextCode = 69,
        )
        args.containsKey("devToStable1113Phase") -> Baseline(
            "devToStable1113", 68L, "0.1.52-dev", "1.1.13",
            "7ebe5211e9a0c0f6a451c3021b8c9dd431dcad5011e6b88d2fd88eb30f57718a",
        )
        args.containsKey("stable1112Phase") -> Baseline(
            "stable1112", 65L, "1.1.11", "1.1.12",
            "bf1e4f66547ed6e5f7ad12c97aa8bc09b612db4643d10b459c0445e328fdac9d", nextCode = 67,
        )
        args.containsKey("devToStable1112Phase") -> Baseline(
            "devToStable1112", 66L, "0.1.51-dev", "1.1.12",
            "190f9430ce9c1f692a5540547f412aa27e77447af16198e3003fcb5a595ddd5f",
        )
        args.containsKey("stable1111Phase") -> Baseline(
            "stable1111", 63L, "1.1.10", "1.1.11",
            "1825c57bd2eb31aff6c5f825d180169ffee215481ddee32d1a95c7dd68b90537", nextCode = 65,
        )
        args.containsKey("devToStable1111Phase") -> Baseline(
            "devToStable1111", 64L, "0.1.50-dev", "1.1.11",
            "c399bc41a1371f1e3b56f9fb557b4f719a2d5ec9bca5d1f4f3167cca5d0153ba",
        )
        args.containsKey("stable1110Phase") -> Baseline(
            "stable1110", 61L, "1.1.9", "1.1.10",
            "33a534c93a3a39340e22d165e0b448aa55467cf630615f75e802ebe6f30a3a6d", nextCode = 63,
        )
        args.containsKey("devToStable1110Phase") -> Baseline(
            "devToStable1110", 62L, "0.1.49-dev", "1.1.10",
            "a5432eccd85d8306556f13d7aa6c242fc0406f901ee1a4f19b87da61edfa41d0",
        )
        args.containsKey("stable119Phase") -> Baseline(
            "stable119", 60L, "1.1.8", "1.1.9",
            "421964ba746adc5b148e532feca66d3735a8d58913759b2b6ca664412eabca0a",
        )
        args.containsKey("devToStable119Phase") -> Baseline(
            "devToStable119", 58L, "0.1.48-dev", "1.1.9",
            "b15ef7cd62fa1eee97c764e22563d9d3d3f012e34013251ecea5a785bc52629b", nextCode = 61,
        )
        args.containsKey("stable118Phase") -> Baseline(
            "stable118", 59L, "1.1.7", "1.1.8",
            "425bcbac3ff8e09c40007a45c1a56b2b36b49f67d59c2d2f22a472ac1a653396",
        )
        args.containsKey("devToStable118Phase") -> Baseline(
            "devToStable118", 58L, "0.1.48-dev", "1.1.8",
            "b15ef7cd62fa1eee97c764e22563d9d3d3f012e34013251ecea5a785bc52629b", nextCode = 60,
        )
        args.containsKey("stable117Phase") -> Baseline(
            "stable117", 57L, "1.1.6", "1.1.7",
            "73d46edef512164c58a41610f8c4ea992b5a346b92e6a87781582ab72b8b9345", nextCode = 59,
        )
        args.containsKey("upgrade048Phase") -> Baseline(
            "upgrade048", 56L, "0.1.47-dev", "0.1.48-dev",
            "fc7339b5df672cb95d92eac85ee62cb869b30921c839020396c085956334b542", nextCode = 58,
        )
        args.containsKey("stableToDev048Phase") -> Baseline(
            "stableToDev048", 57L, "1.1.6", "0.1.48-dev",
            "73d46edef512164c58a41610f8c4ea992b5a346b92e6a87781582ab72b8b9345",
        )
        args.containsKey("devToStable117Phase") -> Baseline(
            "devToStable117", 58L, "0.1.48-dev", "1.1.7",
            requireNotNull(args.getString("expectedDevApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) },
        )
        args.containsKey("stable116Phase") -> Baseline(
            "stable116", 55L, "1.1.5", "1.1.6",
            "ac613d1a89d3bf3bc9c9bb40f745c0197ee6f7529528a14ee7948ba2ba87b3d9", nextCode = 57,
        )
        args.containsKey("upgrade047Phase") -> Baseline(
            "upgrade047", 54L, "0.1.46-dev", "0.1.47-dev",
            "9695f10a8c01534cffc1bcbaf70427ba7f91a531d125b0166ed71b7c839da92f", nextCode = 56,
        )
        args.containsKey("stableToDev047Phase") -> Baseline(
            "stableToDev047", 55L, "1.1.5", "0.1.47-dev",
            "ac613d1a89d3bf3bc9c9bb40f745c0197ee6f7529528a14ee7948ba2ba87b3d9",
        )
        args.containsKey("devToStable116Phase") -> Baseline(
            "devToStable116", 56L, "0.1.47-dev", "1.1.6",
            requireNotNull(args.getString("expectedDevApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) },
        )
        args.containsKey("stable115Phase") -> Baseline(
            "stable115", 53L, "1.1.4", "1.1.5",
            "70d3a88b74fe71bd31ae3dedf8d17687bfe4c08cbc61e4d9ce8931991883d090", nextCode = 55,
        )
        args.containsKey("upgrade046Phase") -> Baseline(
            "upgrade046", 52L, "0.1.45-dev", "0.1.46-dev",
            "dc6f6fa3b0e59c3ca557bc3fb905f5f16f073125ac86037e0355e192e7641332", nextCode = 54,
        )
        args.containsKey("stableToDev046Phase") -> Baseline(
            "stableToDev046", 53L, "1.1.4", "0.1.46-dev",
            "70d3a88b74fe71bd31ae3dedf8d17687bfe4c08cbc61e4d9ce8931991883d090",
        )
        args.containsKey("devToStable115Phase") -> Baseline(
            "devToStable115", 54L, "0.1.46-dev", "1.1.5",
            requireNotNull(args.getString("expectedDevApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) },
        )
        args.containsKey("stable114Phase") -> Baseline(
            "stable114", 51L, "1.1.3", "1.1.4",
            "099b6d8a8ea358e847e9d979df508e92684475ad3673d299cdf30fa52d9e6148", nextCode = 53,
        )
        args.containsKey("upgrade045Phase") -> Baseline(
            "upgrade045", 50L, "0.1.44-dev", "0.1.45-dev",
            "e4e989bd9f26f9de33e72368b7e9c0030e4399ebb22a44f1769c30b87b7173e8", nextCode = 52,
        )
        args.containsKey("devToStable114Phase") -> Baseline(
            "devToStable114", 52L, "0.1.45-dev", "1.1.4",
            requireNotNull(args.getString("expectedDevApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) },
        )
        args.containsKey("stable113Phase") -> Baseline(
            "stable113", 49L, "1.1.2", "1.1.3",
            "2d2280fd88acf688ad7e315b3f07197c9b1583c979a2eacffb8739769aae276a", nextCode = 51,
        )
        args.containsKey("devToStable113Phase") -> Baseline(
            "devToStable113", 50L, "0.1.44-dev", "1.1.3",
            "e4e989bd9f26f9de33e72368b7e9c0030e4399ebb22a44f1769c30b87b7173e8",
        )
        args.containsKey("stable112Phase") -> Baseline(
            "stable112", 48L, "1.1.1", "1.1.2",
            "6c0c82c6d784254badd2ba20a1348f17e8546025912c5b3812b5b63b95214184",
        )
        args.containsKey("upgrade044Phase") -> Baseline(
            "upgrade044", 46L, "0.1.43-dev", "0.1.44-dev",
            "4707a36c639cc2cbebdc560ff0da8b512ba4ed3285b787f7ff9c090bd7527ae3", nextCode = 50,
        )
        args.containsKey("stable111Phase") -> Baseline(
            "stable111", 47L, "1.1.0", "1.1.1",
            "a1d24aa382b0d1d0284257eb2bd48ce5ae693732e5510bc189b7013047263895",
        )
        args.containsKey("stable110Phase") -> Baseline(
            "stable110", 42L, "1.0.0", "1.1.0",
            "2cc644392e5c3333cde00b9c58bc717c828a87310fad7c21d91704ffbc41651f", nextCode = 47,
        )
        args.containsKey("devToStable110Phase") -> Baseline(
            "devToStable110", 46L, "0.1.43-dev", "1.1.0",
            "4707a36c639cc2cbebdc560ff0da8b512ba4ed3285b787f7ff9c090bd7527ae3", nextCode = 47,
        )
        args.containsKey("upgrade043Phase") -> Baseline(
            "upgrade043", 45L, "0.1.42-dev", "0.1.43-dev",
            "70bd88245a259d1f0481b69a2c787c788db54a2bd97854b98e4d59c5969ee757",
        )
        args.containsKey("upgrade042Phase") -> Baseline(
            "upgrade042", 44L, "0.1.41-dev", "0.1.42-dev",
            "cd84ab47c107c8e8403e691bd5f98e597a0fda6d84944ce9f45923fb3cd4506e", nextCode = 45,
        )
        args.containsKey("upgrade041Phase") || args.containsKey("upgrade041LegacyPhase") -> Baseline(
            if (args.containsKey("upgrade041LegacyPhase")) "upgrade041Legacy" else "upgrade041",
            43L, "0.1.40-dev", "0.1.41-dev",
            "664df708e2d84b49c051db98a043db84058078a03a0f08ce717f3fd69394131a", nextCode = 44,
        )
        args.containsKey("upgrade040Phase") -> Baseline(
            "upgrade040", 41L, "0.1.39-dev", "0.1.40-dev",
            "0718516bcadbf62b391e10d6f6e78533bb4dd480c91d2d3dc504ce151939393e", nextCode = 43,
        )
        args.containsKey("upgradeStablePhase") -> Baseline(
            "upgradeStable", 41L, "0.1.39-dev", "1.0.0",
            requireNotNull(args.getString("expectedDevApkSha256")).also { require(it.matches(Regex("[0-9a-f]{64}"))) },
        )
        args.containsKey("upgrade039Phase") -> Baseline(
            "upgrade039", 40L, "0.1.38-dev", "0.1.39-dev",
            "707f799804eeeeaa3bb5cfc83543214221b557c378e03d0c6d8566f9181cf565",
        )
        args.containsKey("upgrade032Phase") -> Baseline(
            "upgrade032", 23L, "0.1.21-dev", "0.1.22-dev",
            "04d4567b34a60000d6a753f551251b699c72a6e3a560dbead5ab45a6d7b9bd26",
        )
        args.containsKey("upgrade031Phase") -> Baseline(
            "upgrade031", 22L, "0.1.20-dev", "0.1.21-dev",
            "fcc7e6b676644b696bb66b47056a4651ebac5ae3ff091278ce8696861d980d8e",
        )
        args.containsKey("upgrade030Phase") -> Baseline(
            "upgrade030", 21L, "0.1.19-dev", "0.1.20-dev",
            "1f87a611d6e45c01bab80651a73a5825125acd927d3cb61e840f8d44cf4538cd",
        )
        args.containsKey("upgrade029Phase") -> Baseline(
            "upgrade029", 20L, "0.1.18-dev", "0.1.19-dev",
            "0f177e4007df327bbcca4f14bf03b8b252d4a357ed907c37a38ae555103410ed",
        )
        args.containsKey("upgrade028Phase") -> Baseline(
            "upgrade028", 19L, "0.1.17-dev", "0.1.18-dev",
            "ba4e6a19055f56ae5695374708f854d6bcbcf418c7b75b5d4dffa09f1c0b8877",
        )
        args.containsKey("upgrade027Phase") -> Baseline(
            "upgrade027", 18L, "0.1.16-dev", "0.1.17-dev",
            "b36384d131b42e1a6f6a2791b8f99785bef8b37441f2ce5f1cf30f0d001685eb",
        )
        args.containsKey("upgrade026Phase") -> Baseline(
            "upgrade026", 17L, "0.1.15-dev", "0.1.16-dev",
            "81112cb7cc95ef4f552d1976c28be2c87e74ddf735e70d68fbe13baafb48ac9b",
        )
        args.containsKey("upgrade025Phase") -> Baseline(
            "upgrade025", 16L, "0.1.14-dev", "0.1.15-dev",
            "9a6f1a2103c848748881a51bb4bc6438d9d2688a6702e7b3690e3698092dfc03",
        )
        args.containsKey("upgrade024Phase") -> Baseline(
            "upgrade024", 15L, "0.1.13-dev", "0.1.14-dev",
            "00500bcebbc87c5c76529c61a23724b1226f3cb19f70ca4b3e8117c344aa90f0",
        )
        args.containsKey("upgrade023Phase") -> Baseline(
            "upgrade023", 14L, "0.1.12-dev", "0.1.13-dev",
            "d929b10b0a3322c14c131264d3a62de4435abd9ae7c1dc47c09a2359ca655fae",
        )
        args.containsKey("upgrade022Phase") -> Baseline(
            "upgrade022", 13L, "0.1.11-dev", "0.1.12-dev",
            "997c384c3c9643d5e238e20613cf96ceba100244f1c71a71fc6aab88a3487dfe",
        )
        else -> Baseline(
            "upgrade021", 12L, "0.1.10-dev", "0.1.11-dev",
            "9126515996bd0cbc5852d19b01ff83bd8f70971c44a70ddf57d2e5d2c1c2cee0",
        )
    }
    private val testId get() = release.id
    private val legacy041 get() = testId == "upgrade041Legacy"
    private val upgrade041 get() = testId == "upgrade041" || legacy041
    private val recentStable get() = testId in setOf(
        "stable110", "devToStable110", "stable111", "stable112", "stable113", "devToStable113",
        "stable114", "devToStable114",
        "stable115", "devToStable115",
        "stable116", "devToStable116",
        "stable117", "devToStable117",
        "stable118", "devToStable118",
        "stable119", "devToStable119",
        "stable1110", "devToStable1110",
        "stable1111", "devToStable1111",
        "stable1113", "devToStable1113",
        "stable1112", "devToStable1112",
        "stable1114", "devToStable1114",
    )
    private val checkSavedHelper get() = testId in setOf(
        "upgrade042", "upgrade043", "upgrade044", "upgrade045", "upgrade046", "stableToDev046",
        "upgrade047", "stableToDev047",
        "upgrade048", "stableToDev048",
        "upgrade049", "stableToDev049", "upgrade050", "stableToDev050",
        "upgrade051", "stableToDev051", "upgrade052", "stableToDev052",
        "upgrade053", "stableToDev053", "upgrade054", "stableToDev054",
    ) || recentStable
    private val phase get() = args.getString("${testId}Phase")
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun version(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }
    private fun apkHash(context: Context): String {
        val digest = MessageDigest.getInstance("SHA-256")
        File(context.applicationInfo.sourceDir).inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) { val count = input.read(buffer); if (count < 0) break; if (count > 0) digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun ciphertext(context: Context) =
        context.getSharedPreferences("tgproxy.private.settings", 0).getString("encrypted_v1", null)!!

    // Both APKs expose the codec API. The AppSettings constructor differs between releases.
    private fun fixture041(secret: String, localPort: Int, legacy: Boolean) = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(if (legacy) 0x54475033 else 0x54475032)
            out.writeInt(localPort); out.writeUTF(secret)
            out.writeBoolean(false); out.writeUTF("192.0.2.10"); out.writeInt(8444)
            out.writeUTF("ab".repeat(32)); out.writeUTF(""); out.writeBoolean(true)
            if (legacy) { out.writeUTF("10.0.2.2"); out.writeInt(3128) }
        }
    }.toByteArray()

    // Inspect the persisted bytes with the emulator's non-exportable key. Re-encoding a
    // decoded object alone would also pass if the old ciphertext had never been migrated.
    private fun assertStored041(context: Context, expected: ByteArray, magic: Int) {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keys.getKey("tgproxy.android.settings.v1", null) as SecretKey
        val plain = SettingsEncryption.decrypt(Base64.decode(ciphertext(context), Base64.NO_WRAP), key)
        try {
            assertEquals("UPGRADE_STORED_MAGIC", magic, ByteBuffer.wrap(plain).int)
            assertTrue("UPGRADE_STORED_PAYLOAD", expected.contentEquals(plain))
        } finally { plain.fill(0) }
    }

    private fun awaitStoppedProfile() {
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
        while (!AppRuntime.state.value.hasSavedSettings && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
        assertTrue("UPGRADE_PROFILE_NOT_READY", AppRuntime.state.value.hasSavedSettings)
        assertTrue("UPGRADE_LISTENER_UNEXPECTED", AppRuntime.state.value.status == io.github.byshadow64.tgproxy.ui.ProxyStatus.STOPPED)
    }

    private fun prepareHelperProfile(context: Context, legacy: Boolean): String {
        val store = SecureSettingsStore(context)
        val original = checkNotNull(store.load())
        val port = if (original.port == 2443) 3443 else 2443
        val old = fixture041(original.secretHex, port, legacy)
        val expected = fixture041(original.secretHex, port, legacy = false)
        try {
            store.save(SettingsCodec.decode(old))
            assertStored041(context, old, if (legacy) 0x54475033 else 0x54475032)
            val saved = checkNotNull(store.load())
            assertTrue("UPGRADE_PREPARED_PROFILE", saved.secretHex == original.secretHex && saved.port == port &&
                saved.helperRegistryManaged && !saved.helperEnabled && saved.helperToken.isEmpty())
            return hash(expected)
        } finally { old.fill(0); expected.fill(0) }
    }

    private fun verifySavedHelper(context: Context, settings: AppSettings) {
        val state = AppRuntime.state.value
        assertTrue("UPGRADE_SAVED_HELPER_MISSING", state.hasSavedSettings && state.settings == settings.ui() &&
            settings.helperRegistryManaged && !settings.helperEnabled && settings.helperToken.isEmpty() &&
            settings.helperHost == "192.0.2.10" && settings.helperPort == 8444 && settings.helperFingerprint == "ab".repeat(32))
        // Check the prospective mode switch in memory only. Do not start a listener or request a lease.
        val enabled = state.settings.copy(helperEnabled = true)
        val candidate = state.savedHelperStart(settings)
        assertTrue("UPGRADE_SAVED_HELPER_UNUSABLE", candidate != null && candidate.ui() == enabled &&
            candidate.secretHex == settings.secretHex && candidate.port == settings.port)
        val expected = fixture041(settings.secretHex, settings.port, legacy = false)
        try { assertStored041(context, expected, 0x54475032) } finally { expected.fill(0) }
        assertTrue("UPGRADE_UNEXPECTED_START", AppRuntime.state.value.status == io.github.byshadow64.tgproxy.ui.ProxyStatus.STOPPED)
    }

    // Exercise three independent non-default choices across the UI upgrade.
    private val savedAppearance get() = Appearance(ThemeMode.LIGHT, GlassStyle.SAPPHIRE, GlassStyle.AMBER)

    private fun verifyAppearance(context: Context) {
        val icon = LauncherIcons.current(context)
        assertEquals(savedAppearance, AppearancePreferences.from(context).read(icon))
    }

    private fun snapshot(context: Context): JSONObject {
        val settings = SecureSettingsStore(context).load()!!
        val ciphertext = ciphertext(context)
        val encoded = SettingsCodec.encode(settings)
        return try {
            JSONObject().put("versionCode", version(context))
                .put("ciphertextSha256", hash(ciphertext.toByteArray()))
                .put("settingsSha256", hash(encoded)).put("secretSha256", hash(settings.secretHex.toByteArray()))
                .put("registryPublicKeySha256", hash(RegistryDeviceIdentityProvider().publicKeySpki()))
                .put("localPort", settings.port).put("helperRegistryManaged", settings.helperRegistryManaged)
                .put("ownedEmulatorProfile", true)
        } finally { encoded.fill(0) }
    }
    private fun emit(name: String, receipt: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("tgproxy_receipt_name", name); putString("tgproxy_receipt_json", receipt.toString())
        })
    }
    @Test fun prepareOriginal020Profile() {
        assumeTrue(phase == "prepare")
        assumeTrue("Owned emulator only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("UPGRADE_REQUIRES_PREVIOUS_VERSION_CODE", release.code, version(context))
        assertEquals(release.name, context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        assertEquals("UPGRADE_REQUIRES_EXACT_ORIGINAL_APK", release.sha256, apkHash(context))
        // Keep this owned-emulator verification entirely away from production update endpoints.
        val updates = context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE)
        val policy = JSONObject().put("automatic", updates.getBoolean("automatic", true))
            .put("wifi", updates.getBoolean("wifi", true))
        File(context.filesDir, "$testId-update-policy.json").writeText(policy.toString())
        assertTrue(updates.edit().putBoolean("automatic", false).putBoolean("wifi", false).commit())
        if (release.code >= 65L) {
            assertTrue(LauncherIcons.apply(context, savedAppearance.icon.id))
            AppearancePreferences.from(context).save(savedAppearance)
            verifyAppearance(context)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            if (upgrade041 || checkSavedHelper) awaitStoppedProfile() else Thread.sleep(500)
            if (testId in setOf(
                    "stableToDev046", "stableToDev047", "stableToDev048", "stableToDev049",
                    "stableToDev050", "stableToDev051", "stableToDev052", "stableToDev053", "stableToDev054",
                )
            ) {
                // Reproduce an explicit Dev selection without contacting the public update feed.
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (!UpdateManager.isInitializedReady && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                assertTrue(UpdateManager.isInitializedReady && UpdateManager.state.value.stableChannel)
                assertTrue(updates.edit().putBoolean("stable_channel", false)
                    .putInt("dev_selected_on_stable_build", release.code.toInt()).remove("checked").commit())
            }
            assertNotNull("UPGRADE_PROFILE_REQUIRED", SecureSettingsStore(context).load())
            val expectedTgp2 = if (legacy041 || checkSavedHelper) prepareHelperProfile(context, legacy041) else null
            val baseline = snapshot(context).put("originalApkSha256", release.sha256)
                .put("devFloor", updates.getLong("highest_code", 0))
            if (expectedTgp2 != null) baseline.put("expectedTgp2Sha256", expectedTgp2)
            File(context.filesDir, "$testId-baseline.json").writeText(baseline.toString())
            emit("$testId-baseline", baseline)
        }
    }
    @Test fun verifyCode13PreservesExactPrivateProfileAndDeviceKey() {
        assumeTrue(phase == "verify")
        assumeTrue("Owned emulator only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("UPGRADE_REQUIRES_NEXT_VERSION_CODE", release.nextCode, version(context))
        assertEquals(release.nextName, context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        val finalHash = InstrumentationRegistry.getArguments().getString("expectedFinalApkSha256")!!
        assertTrue("UPGRADE_EXACT_FINAL_HASH_REQUIRED", finalHash.matches(Regex("[0-9a-f]{64}")))
        assertEquals("UPGRADE_REQUIRES_EXACT_FINAL_APK", finalHash, apkHash(context))
        val baseline = JSONObject(File(context.filesDir, "$testId-baseline.json").readText())
        assertEquals("UPGRADE_REQUIRES_PREVIOUS_BASELINE", release.code, baseline.getLong("versionCode"))
        assertEquals("UPGRADE_REQUIRES_ORIGINAL_BASELINE", release.sha256, baseline.getString("originalApkSha256"))
        assertFalse("UPGRADE_AUTO_CHECK_MUST_STAY_DISABLED_DURING_TESTS", context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE).getBoolean("automatic", true))
        ActivityScenario.launch(MainActivity::class.java).use {
            if (upgrade041 || checkSavedHelper) awaitStoppedProfile()
            if (upgrade041 || checkSavedHelper || testId in setOf("upgradeStable", "upgrade039", "upgrade040")) {
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (!UpdateManager.isInitializedReady && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                assertTrue(UpdateManager.isInitializedReady)
                assertEquals(testId == "upgradeStable" || recentStable, UpdateManager.state.value.stableChannel)
                val updates = context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE)
                assertEquals(testId == "upgradeStable" || recentStable, updates.getBoolean("stable_channel", false))
                assertEquals(baseline.optLong("devFloor", 0), updates.getLong("highest_code", 0))
            }
            val afterLaunch = if (legacy041) hash(ciphertext(context).toByteArray()) else null
            val now = snapshot(context)
            if (release.code >= 65L) {
                verifyAppearance(context)
                now.put("appearancePreserved", true)
            }
            for (field in listOf("secretSha256", "registryPublicKeySha256", "localPort", "helperRegistryManaged"))
                assertEquals("UPGRADE_CHANGED_$field", baseline.get(field), now.get(field))
            val settings = SecureSettingsStore(context).load()!!
            if (settings.helperRegistryManaged) assertTrue("UPGRADE_BEARER_PERSISTED", settings.helperToken.isEmpty())
            if (legacy041) {
                assertNotEquals("UPGRADE_LEGACY_NOT_REWRITTEN", baseline.getString("ciphertextSha256"), afterLaunch)
                assertEquals("UPGRADE_REPEATED_REWRITE", afterLaunch, now.getString("ciphertextSha256"))
                assertEquals("UPGRADE_CANONICAL_TGP2", baseline.getString("expectedTgp2Sha256"), now.getString("settingsSha256"))
                assertTrue("UPGRADE_CHANGED_HELPER", settings.helperRegistryManaged && !settings.helperEnabled &&
                    settings.helperHost == "192.0.2.10" && settings.helperPort == 8444 &&
                    settings.helperFingerprint == "ab".repeat(32) && settings.helperToken.isEmpty())
                val expected = fixture041(settings.secretHex, baseline.getInt("localPort"), legacy = false)
                try { assertStored041(context, expected, 0x54475032) } finally { expected.fill(0) }
                val again = snapshot(context)
                for (field in listOf("ciphertextSha256", "settingsSha256", "secretSha256", "registryPublicKeySha256", "localPort", "helperRegistryManaged"))
                    assertEquals("UPGRADE_REREAD_$field", now.get(field), again.get(field))
                now.put("legacyTgp3MigratedToTgp2", true)
            } else {
                for (field in listOf("ciphertextSha256", "settingsSha256"))
                    assertEquals("UPGRADE_CHANGED_$field", baseline.get(field), now.get(field))
                if (checkSavedHelper) {
                    assertEquals("UPGRADE_CANONICAL_TGP2", baseline.getString("expectedTgp2Sha256"), now.getString("settingsSha256"))
                    verifySavedHelper(context, settings)
                    now.put("disabledRegisteredHelperPreserved", true).put("savedHelperStartReady", true)
                }
            }
            now.put("preserved", true).put("originalPreviousRelease", true).put("privateFixture", false)
            emit("$testId-verified", now)
        }
    }
    @Test fun restoreOwnedEmulatorUpdatePolicy() {
        assumeTrue(phase == "restore")
        assumeTrue("Owned emulator only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.filesDir, "$testId-update-policy.json")
        val policy = JSONObject(file.readText())
        assertTrue(context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic", policy.getBoolean("automatic"))
            .putBoolean("wifi", policy.getBoolean("wifi")).commit())
        file.delete()
    }
}

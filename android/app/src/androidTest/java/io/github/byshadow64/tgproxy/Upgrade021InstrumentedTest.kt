package io.github.byshadow64.tgproxy

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Verify a signed in-place upgrade retains ciphertext, settings and the installation key. */
@RunWith(AndroidJUnit4::class)
class Upgrade021InstrumentedTest {
    private data class Baseline(val id: String, val code: Long, val name: String, val nextName: String, val sha256: String)
    private val args get() = InstrumentationRegistry.getArguments()
    private val release get() = when {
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
    private fun snapshot(context: Context): JSONObject {
        val settings = SecureSettingsStore(context).load()!!
        val ciphertext = context.getSharedPreferences("tgproxy.private.settings", 0).getString("encrypted_v1", null)!!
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
        ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(500)
            assertNotNull("UPGRADE_PROFILE_REQUIRED", SecureSettingsStore(context).load())
            val baseline = snapshot(context).put("originalApkSha256", release.sha256)
                .put("devFloor", updates.getLong("highest_code", 0))
            File(context.filesDir, "$testId-baseline.json").writeText(baseline.toString())
            emit("$testId-baseline", baseline)
        }
    }
    @Test fun verifyCode13PreservesExactPrivateProfileAndDeviceKey() {
        assumeTrue(phase == "verify")
        assumeTrue("Owned emulator only", Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("UPGRADE_REQUIRES_NEXT_VERSION_CODE", release.code + 1, version(context))
        assertEquals(release.nextName, context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        val finalHash = InstrumentationRegistry.getArguments().getString("expectedFinalApkSha256")!!
        assertTrue("UPGRADE_EXACT_FINAL_HASH_REQUIRED", finalHash.matches(Regex("[0-9a-f]{64}")))
        assertEquals("UPGRADE_REQUIRES_EXACT_FINAL_APK", finalHash, apkHash(context))
        val baseline = JSONObject(File(context.filesDir, "$testId-baseline.json").readText())
        assertEquals("UPGRADE_REQUIRES_PREVIOUS_BASELINE", release.code, baseline.getLong("versionCode"))
        assertEquals("UPGRADE_REQUIRES_ORIGINAL_BASELINE", release.sha256, baseline.getString("originalApkSha256"))
        assertFalse("UPGRADE_AUTO_CHECK_MUST_STAY_DISABLED_DURING_TESTS", context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE).getBoolean("automatic", true))
        ActivityScenario.launch(MainActivity::class.java).use {
            if (testId == "upgradeStable" || testId == "upgrade039") {
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (!UpdateManager.isInitializedReady && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
                assertTrue(UpdateManager.isInitializedReady)
                assertEquals(testId == "upgradeStable", UpdateManager.state.value.stableChannel)
                val updates = context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE)
                assertEquals(testId == "upgradeStable", updates.getBoolean("stable_channel", false))
                assertEquals(baseline.optLong("devFloor", 0), updates.getLong("highest_code", 0))
            }
            val now = snapshot(context)
            for (field in listOf("ciphertextSha256", "settingsSha256", "secretSha256", "registryPublicKeySha256", "localPort", "helperRegistryManaged"))
                assertEquals("UPGRADE_CHANGED_$field", baseline.get(field), now.get(field))
            val settings = SecureSettingsStore(context).load()!!
            if (settings.helperRegistryManaged) assertTrue("UPGRADE_BEARER_PERSISTED", settings.helperToken.isEmpty())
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

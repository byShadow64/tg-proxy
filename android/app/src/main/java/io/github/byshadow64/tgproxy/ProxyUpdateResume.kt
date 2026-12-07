package io.github.byshadow64.tgproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat

internal data class PendingProxyResume(
    val session: Int,
    val targetVersion: Long,
    val boot: Int,
    val createdAt: Long,
) {
    fun matches(version: Long, currentBoot: Int, now: Long): Boolean =
        session >= 0 && targetVersion > 0 && version == targetVersion &&
            boot >= 0 && boot == currentBoot && createdAt in 0..now && now - createdAt <= MAX_AGE_MS

    companion object {
        // A system confirmation left open indefinitely must not authorize a later reinstall.
        internal const val MAX_AGE_MS = 15 * 60 * 1000L
    }
}

/** One-time permission to restore the applied profile after our verified installer replaces the app. */
internal object ProxyUpdateResume {
    private fun preferences(context: Context) = context.getSharedPreferences("tgproxy.private.update_resume", Context.MODE_PRIVATE)

    private fun bootCount(context: Context) = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    @Synchronized fun arm(context: Context, session: Int, targetVersion: Long) {
        val edit = preferences(context).edit().clear()
        val boot = bootCount(context)
        if (session >= 0 && targetVersion > BuildConfig.VERSION_CODE && boot >= 0 && AppRuntime.runningSettings() != null) {
            edit.putInt("session", session).putLong("version", targetVersion)
                .putInt("boot", boot).putLong("elapsed", SystemClock.elapsedRealtime())
        }
        edit.commit()
    }

    @Synchronized fun cancel(context: Context, session: Int? = null) {
        val prefs = preferences(context)
        if (prefs.contains("session") && (session == null || prefs.getInt("session", -1) == session)) {
            prefs.edit().clear().commit()
        }
    }

    private fun matches(context: Context, version: Long): Boolean {
        val prefs = preferences(context)
        if (!prefs.contains("session")) return false
        return PendingProxyResume(prefs.getInt("session", -1), prefs.getLong("version", -1),
            prefs.getInt("boot", -1), prefs.getLong("elapsed", -1))
            .matches(version, bootCount(context), SystemClock.elapsedRealtime())
    }

    @Synchronized fun pending(context: Context, version: Long = BuildConfig.VERSION_CODE.toLong()): Boolean =
        matches(context, version)

    @Synchronized fun consume(context: Context): Boolean =
        matches(context, BuildConfig.VERSION_CODE.toLong()) && preferences(context).edit().clear().commit()
}

class ProxyPackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            if (!ProxyUpdateResume.pending(context)) {
                ProxyUpdateResume.cancel(context)
                return
            }
            ContextCompat.startForegroundService(context,
                Intent(context, ProxyService::class.java).setAction(ProxyService.ACTION_RESTORE_AFTER_UPDATE))
        } catch (_: RuntimeException) {
            // Some system policies still reject promotion. Do not retry on a subsequent ordinary launch.
            runCatching { ProxyUpdateResume.cancel(context) }
        }
    }
}

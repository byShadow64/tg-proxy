package io.github.byshadow64.tgproxy

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.content.pm.PackageManager.DONT_KILL_APP
import android.os.Build
import androidx.annotation.DrawableRes

/** PackageManager is the source of truth, including after an in-place update. */
object LauncherIcons {
    private const val DEFAULT = "emerald"
    private val aliases = mapOf(
        DEFAULT to "Emerald", "sapphire" to "Sapphire", "pearl" to "Pearl", "amber" to "Amber",
    )

    @DrawableRes
    fun preview(id: String): Int = when (id) {
        "sapphire" -> R.drawable.tg_proxy_glass_sapphire
        "pearl" -> R.drawable.tg_proxy_glass_pearl
        "amber" -> R.drawable.tg_proxy_glass_amber
        else -> R.drawable.tg_proxy_glass
    }

    @DrawableRes
    fun adaptive(id: String): Int = when (id) {
        "sapphire" -> R.mipmap.ic_launcher_sapphire
        "pearl" -> R.mipmap.ic_launcher_pearl
        "amber" -> R.mipmap.ic_launcher_amber
        else -> R.mipmap.ic_launcher
    }

    private fun component(context: Context, id: String) = ComponentName(
        context.packageName, "io.github.byshadow64.tgproxy.launcher." + aliases.getValue(id),
    )

    private fun active(context: Context) = aliases.keys.filter { id ->
        when (context.packageManager.getComponentEnabledSetting(component(context, id))) {
            COMPONENT_ENABLED_STATE_DEFAULT -> id == DEFAULT
            COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
    }

    fun current(context: Context): String = active(context).firstOrNull() ?: DEFAULT

    @Synchronized
    fun apply(context: Context, id: String): Boolean {
        if (id !in aliases) return false
        val pm = context.packageManager
        return try {
            val previous = active(context)
            if (previous == listOf(id)) return true
            // Enable first on older systems so interruption cannot leave the app inaccessible.
            val changes = listOf(id) + (previous - id)
            fun target(key: String) = if (key == id) COMPONENT_ENABLED_STATE_ENABLED
                else COMPONENT_ENABLED_STATE_DISABLED
            if (Build.VERSION.SDK_INT >= 33) {
                pm.setComponentEnabledSettings(changes.map { key ->
                    PackageManager.ComponentEnabledSetting(component(context, key), target(key), DONT_KILL_APP)
                })
            } else {
                for (key in changes) {
                    pm.setComponentEnabledSetting(component(context, key), target(key), DONT_KILL_APP)
                }
            }
            active(context) == listOf(id)
        } catch (_: RuntimeException) {
            // Some OEM launchers restrict component changes. Leave the proxy running.
            false
        }
    }
}

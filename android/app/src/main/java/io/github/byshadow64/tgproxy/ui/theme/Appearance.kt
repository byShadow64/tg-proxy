package io.github.byshadow64.tgproxy.ui.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.core.content.edit
import io.github.byshadow64.tgproxy.R
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class GlassStyle(val id: String, @StringRes val title: Int) {
    EMERALD("emerald", R.string.appearance_emerald),
    SAPPHIRE("sapphire", R.string.appearance_sapphire),
    PEARL("pearl", R.string.appearance_pearl),
    AMBER("amber", R.string.appearance_amber);

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: EMERALD
    }
}

enum class ThemeMode(val id: String, @StringRes val title: Int) {
    SYSTEM("system", R.string.appearance_system),
    LIGHT("light", R.string.appearance_light),
    DARK("dark", R.string.appearance_dark);

    fun isDark(systemDark: Boolean) = this == DARK || (this == SYSTEM && systemDark)
}

data class Appearance(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val style: GlassStyle = GlassStyle.EMERALD,
    val icon: GlassStyle = GlassStyle.EMERALD,
)

/** Separate from the encrypted proxy profile. The launcher owns the icon selection. */
internal class AppearancePreferences(private val prefs: SharedPreferences) {
    companion object {
        fun from(context: Context) = AppearancePreferences(context.getSharedPreferences("appearance", Context.MODE_PRIVATE))

        // Changing only the launcher alias does not generate a SharedPreferences callback.
        private val savedChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val changes = savedChanges.asSharedFlow()
    }

    fun read(launcherIcon: String): Appearance {
        val saved = prefs.all
        return Appearance(
            theme = ThemeMode.entries.firstOrNull { it.id == saved["theme"] } ?: ThemeMode.SYSTEM,
            style = GlassStyle.fromId(saved["style"] as? String),
            icon = GlassStyle.fromId(launcherIcon),
        )
    }

    fun save(appearance: Appearance) {
        prefs.edit {
            putString("theme", appearance.theme.id)
            putString("style", appearance.style.id)
        }
        savedChanges.tryEmit(Unit)
    }
}

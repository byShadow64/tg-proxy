package io.github.byshadow64.tgproxy.ui

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppearancePreferencesTest {
    @Test fun onlyModeAndStyleArePersistedAndInvalidEntriesAreIgnored() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-appearance"
        context.deleteSharedPreferences(name)
        try {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val store = AppearancePreferences(prefs)
            assertEquals(Appearance(), store.read("emerald"))
            for (mode in ThemeMode.entries) {
                for (style in GlassStyle.entries) {
                    val choice = Appearance(mode, style, GlassStyle.AMBER)
                    store.save(choice)
                    assertEquals(mapOf("theme" to mode.id, "style" to style.id), prefs.all)
                    val reloaded = AppearancePreferences(prefs).read("sapphire")
                    assertEquals(choice.copy(icon = GlassStyle.SAPPHIRE), reloaded)
                }
            }
            prefs.edit().putString("theme", "obsolete").putInt("style", 1).apply()
            assertEquals(Appearance(), store.read("unknown"))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}

package io.github.byshadow64.tgproxy.ui

import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.ThemeMode
import io.github.byshadow64.tgproxy.ui.theme.palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceTest {
    @Test fun systemTracksDeviceAndExplicitModesOverrideIt() {
        for (systemDark in listOf(false, true)) {
            assertEquals(systemDark, Appearance().theme.isDark(systemDark))
            assertFalse(ThemeMode.LIGHT.isDark(systemDark))
            assertTrue(ThemeMode.DARK.isDark(systemDark))
        }
    }

    @Test fun originalLookIsDefaultAndEachStyleHasItsOwnGlassAndGraphColors() {
        assertEquals(GlassStyle.EMERALD, Appearance().style)
        assertEquals(GlassStyle.EMERALD, Appearance().icon)
        assertEquals(listOf("emerald", "sapphire", "pearl", "amber"), GlassStyle.entries.map { it.id })
        for (style in GlassStyle.entries) assertEquals(style, GlassStyle.fromId(style.id))
        for (dark in listOf(false, true)) {
            val palettes = GlassStyle.entries.map { it.palette(dark) }
            assertEquals(4, palettes.map { it.colors.background }.distinct().size)
            assertEquals(4, palettes.map { it.lens }.distinct().size)
            assertEquals(4, palettes.map { it.download }.distinct().size)
            assertEquals(4, palettes.map { it.colors.secondary }.distinct().size)
        }
    }
}

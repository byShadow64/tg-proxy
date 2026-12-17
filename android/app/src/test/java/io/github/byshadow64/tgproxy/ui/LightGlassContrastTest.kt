package io.github.byshadow64.tgproxy.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import io.github.byshadow64.tgproxy.ui.theme.GlassPalette
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.palette
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the actual sRGB palette without launching an activity or comparing device-specific images. */
class LightGlassContrastTest {
    private fun eachLight(test: GlassPalette.() -> Unit) {
        GlassStyle.entries.forEach { it.palette(dark = false).test() }
    }

    private fun contrast(ink: Color, surface: Color, minimum: Float = 4.5f) {
        val a = ink.compositeOver(surface).luminance()
        val b = surface.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("Contrast $ratio for $ink on $surface must be at least $minimum", ratio >= minimum)
    }

    @Test fun headingsJournalAndFilterLabelsStayReadableOverBothWindowGlows() = eachLight {
        val backgrounds = listOf(colors.background, colors.surface,
            topGlow.compositeOver(colors.background), bottomGlow.compositeOver(colors.background))
        for (background in backgrounds) {
            contrast(colors.onBackground, background, 7f)
            for (ink in listOf(colors.onSurfaceVariant, colors.primary, GlassPalette.lightWarning, colors.error)) {
                contrast(ink, background)
                contrast(ink, ink.copy(alpha = 0.14f).compositeOver(background))
            }
        }
        contrast(colors.error, colors.errorContainer)
        contrast(colors.inverseOnSurface, colors.inverseSurface)
    }

    @Test fun whiteActionTextSurvivesBothReflectionsAndDisabledControlsStayReadable() = eachLight {
        for (stop in action) {
            // Conservatively stack both corner reflections at maximum intensity.
            val bright = actionGlint.compositeOver(actionGloss.compositeOver(stop))
            contrast(colors.onPrimary, bright)
        }
        contrast(colors.onPrimaryContainer, colors.primaryContainer)
        contrast(disabledInk, disabledFill)
        contrast(colors.onSurfaceVariant, colors.surfaceContainerLow)
        contrast(colors.outline, colors.surfaceContainerLow, 3f)
        contrast(colors.primary, colors.surfaceContainerLowest)
    }

    @Test fun movingLensKeepsBothTabLabelsLegibleOverDarkContent() = eachLight {
        for (end in listOf(railTop, railBottom)) {
            val rail = end.compositeOver(Color.Black)
            val moving = Color.Black.copy(alpha = GlassPalette.LENS_BACKDROP_ALPHA).compositeOver(rail)
            for (surface in listOf(rail, lens, moving)) {
                contrast(colors.onPrimaryContainer, surface)
                contrast(colors.onSurfaceVariant, surface)
            }
        }
    }

    @Test fun trafficValuesAndIdleBaselinesRemainVisibleOnBothGraphPanels() = eachLight {
        for ((ink, panel) in listOf(colors.primary to colors.primaryContainer, colors.secondary to colors.secondaryContainer)) {
            contrast(colors.onSurface, panel, 7f)
            contrast(colors.onSurfaceVariant, panel)
            contrast(ink, panel, 3f)
            contrast(ink.copy(alpha = GlassPalette.GRAPH_BASELINE_ALPHA), panel, 3f)
        }
    }

    @Test fun darkStylesKeepControlsAndGraphsReadable() {
        for (style in GlassStyle.entries) {
            val glass = style.palette(dark = true)
            val colors = glass.colors
            contrast(colors.onBackground, glass.topGlow.compositeOver(colors.background), 7f)
            contrast(colors.onBackground, glass.bottomGlow.compositeOver(colors.background), 7f)
            contrast(Color.White, glass.lens)
            contrast(Color.White, glass.action[2])
            contrast(colors.onSurfaceVariant, colors.surfaceContainerHigh)
            contrast(glass.download, colors.surfaceContainerHigh, 3f)
            contrast(colors.secondary, colors.surfaceContainerHigh, 3f)
        }
    }
}

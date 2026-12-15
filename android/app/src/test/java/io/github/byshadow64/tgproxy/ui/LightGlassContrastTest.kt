package io.github.byshadow64.tgproxy.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import io.github.byshadow64.tgproxy.ui.theme.LightColors
import io.github.byshadow64.tgproxy.ui.theme.LightGlass
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the actual sRGB palette without launching an activity or comparing device-specific images. */
class LightGlassContrastTest {
    private val colors = LightColors

    private fun contrast(ink: Color, surface: Color, minimum: Float = 4.5f) {
        val a = ink.compositeOver(surface).luminance()
        val b = surface.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("Contrast $ratio for $ink on $surface must be at least $minimum", ratio >= minimum)
    }

    @Test fun headingsJournalAndFilterLabelsStayReadableOverBothWindowGlows() {
        val backgrounds = listOf(colors.background, colors.surface,
            LightGlass.topGlow.compositeOver(colors.background), LightGlass.bottomGlow.compositeOver(colors.background))
        for (background in backgrounds) {
            contrast(colors.onBackground, background, 7f)
            for (ink in listOf(colors.onSurfaceVariant, colors.primary, LightGlass.warning, colors.error)) {
                contrast(ink, background)
                contrast(ink, ink.copy(alpha = 0.14f).compositeOver(background))
            }
        }
        contrast(colors.error, colors.errorContainer)
        contrast(colors.inverseOnSurface, colors.inverseSurface)
    }

    @Test fun whiteActionTextSurvivesBothReflectionsAndDisabledControlsStayReadable() {
        for (stop in LightGlass.action) {
            // Conservatively stack both corner reflections at maximum intensity.
            val bright = LightGlass.actionGlint.compositeOver(LightGlass.actionGloss.compositeOver(stop))
            contrast(colors.onPrimary, bright)
        }
        contrast(colors.onPrimaryContainer, colors.primaryContainer)
        contrast(LightGlass.disabledInk, LightGlass.disabledFill)
        contrast(colors.onSurfaceVariant, colors.surfaceContainerLow)
        contrast(colors.outline, colors.surfaceContainerLow, 3f)
        contrast(colors.primary, colors.surfaceContainerLowest)
    }

    @Test fun movingLensKeepsBothTabLabelsLegibleOverDarkContent() {
        for (end in listOf(LightGlass.railTop, LightGlass.railBottom)) {
            val rail = end.compositeOver(Color.Black)
            val moving = Color.Black.copy(alpha = LightGlass.LENS_BACKDROP_ALPHA).compositeOver(rail)
            for (surface in listOf(rail, LightGlass.lens, moving)) {
                contrast(colors.onPrimaryContainer, surface)
                contrast(colors.onSurfaceVariant, surface)
            }
        }
    }

    @Test fun trafficValuesAndIdleBaselinesRemainVisibleOnBothGraphPanels() {
        for ((ink, panel) in listOf(colors.primary to colors.primaryContainer, colors.secondary to colors.secondaryContainer)) {
            contrast(colors.onSurface, panel, 7f)
            contrast(colors.onSurfaceVariant, panel)
            contrast(ink, panel, 3f)
            contrast(ink.copy(alpha = LightGlass.GRAPH_BASELINE_ALPHA), panel, 3f)
        }
    }
}

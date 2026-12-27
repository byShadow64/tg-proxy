package io.github.byshadow64.tgproxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val type = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontSize = 26.sp, lineHeight = 32.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-0.65).sp),
        titleLarge = titleLarge.copy(fontSize = 22.sp, lineHeight = 27.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-0.45).sp),
        titleMedium = titleMedium.copy(fontSize = 17.sp, lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        labelMedium = labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
    )
}

/** Ambient light and navigation glass share the active accent. */
internal class GlassPalette(
    val colors: ColorScheme,
    val topGlow: Color,
    val bottomGlow: Color,
    val action: List<Color>,
    val railTop: Color,
    val railBottom: Color,
    val lens: Color,
    val disabledInk: Color,
    val disabledFill: Color,
) {
    val download = colors.primary

    companion object {
        const val LENS_BACKDROP_ALPHA = 0.14f
        const val GRAPH_BASELINE_ALPHA = 0.72f
        val lightWarning = Color(0xFF794400)
    }
}

// Use neutral surfaces for reading and reserve saturated ink for controls, status and traffic.
private fun palette(dark: Boolean, ink: Color, lensTint: Color): GlassPalette {
    val surface = if (dark) Color(0xFF20252D) else Color.White
    val foreground = if (dark) Color(0xFFF3F5F9) else Color(0xFF17212B)
    val base = if (dark) Color(0xFF101218) else Color(0xFFF3F5F8)
    val background = lerp(base, ink, if (dark) 0.036f else 0.052f)
    val secondary = lerp(ink, if (dark) Color(0xFFBBC8DB) else Color(0xFF304665), 0.76f)
    val muted = if (dark) Color(0xFFBFC8D5) else Color(0xFF414D60)
    val primaryContainer = lerp(surface, ink, if (dark) 0.13f else 0.085f)
    val colors = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = ink, onPrimary = if (dark) base else Color.White,
        primaryContainer = primaryContainer, onPrimaryContainer = lerp(ink, foreground, 0.64f),
        secondary = secondary, onSecondary = if (dark) base else Color.White,
        secondaryContainer = lerp(surface, secondary, 0.09f), onSecondaryContainer = foreground,
        background = background, onBackground = foreground, surface = surface, onSurface = foreground,
        surfaceTint = ink, onSurfaceVariant = muted, surfaceVariant = lerp(surface, foreground, 0.072f),
        surfaceContainerLowest = if (dark) Color(0xFF11141A) else Color.White,
        surfaceContainerLow = if (dark) Color(0xFF191E25) else Color(0xFFF9FAFC),
        surfaceContainer = if (dark) Color(0xFF21272F) else Color(0xFFF1F4F7),
        surfaceContainerHigh = if (dark) Color(0xFF292F38) else Color(0xFFEDF1F5),
        surfaceContainerHighest = if (dark) Color(0xFF343D48) else Color(0xFFE0E6ED),
        outline = if (dark) Color(0xFF8995A6) else Color(0xFF687586),
        outlineVariant = if (dark) Color(0xFF48515D) else Color(0xFFB6C2CF),
        inverseSurface = foreground, inverseOnSurface = surface, inversePrimary = primaryContainer,
        error = if (dark) Color(0xFFFFAAA7) else Color(0xFF942038),
        errorContainer = if (dark) Color(0xFF4F272D) else Color(0xFFFEE9EB),
        onErrorContainer = if (dark) Color(0xFFFFDAD9) else Color(0xFF630E23),
    )
    return GlassPalette(
        colors = colors,
        topGlow = ink.copy(alpha = if (dark) 0.10f else 0.07f),
        bottomGlow = ink.copy(alpha = if (dark) 0.045f else 0.035f),
        action = listOf(lerp(ink, Color.White, 0.06f), ink, lerp(ink, Color.Black, 0.055f)),
        railTop = surface.copy(alpha = 0.95f),
        railBottom = colors.surfaceContainerLow.copy(alpha = 0.96f),
        lens = if (dark) lerp(surface, lensTint, 0.74f) else lerp(surface, ink, 0.16f),
        disabledInk = if (dark) Color(0xFFA4AFBD) else Color(0xFF546173),
        disabledFill = if (dark) Color(0xFF303640) else Color(0xFFE9EDF2),
    )
}

private val styles = GlassStyle.entries.associateWith { style ->
    val (day, night, lensTint) = when (style) {
        GlassStyle.EMERALD -> Triple(Color(0xFF005F4D), Color(0xFF5AF1B5), Color(0xFF08715A))
        GlassStyle.SAPPHIRE -> Triple(Color(0xFF164EA4), Color(0xFF8BBEFF), Color(0xFF255FB5))
        GlassStyle.PEARL -> Triple(Color(0xFF58419D), Color(0xFFCAB4FF), Color(0xFF6A4BB8))
        GlassStyle.AMBER -> Triple(Color(0xFF853D04), Color(0xFFFFBE80), Color(0xFF9B4A13))
    }
    palette(false, day, day) to palette(true, night, lensTint)
}

internal fun GlassStyle.palette(dark: Boolean): GlassPalette =
    styles.getValue(this).let { if (dark) it.second else it.first }

internal val LocalGlass = staticCompositionLocalOf { GlassStyle.EMERALD.palette(dark = false) }
internal val LocalAppearance = staticCompositionLocalOf { Appearance() }

@Composable
fun TgProxyTheme(appearance: Appearance = Appearance(), content: @Composable () -> Unit) {
    val glass = appearance.style.palette(appearance.theme.isDark(isSystemInDarkTheme()))
    CompositionLocalProvider(LocalGlass provides glass, LocalAppearance provides appearance) {
        MaterialTheme(colorScheme = glass.colors, typography = type, content = content)
    }
}

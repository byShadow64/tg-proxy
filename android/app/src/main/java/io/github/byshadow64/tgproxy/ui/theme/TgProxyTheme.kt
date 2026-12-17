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

private val LightColors = lightColorScheme(
    primary = Color(0xFF005D43),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC8F5E3),
    onPrimaryContainer = Color(0xFF003E30),
    secondary = Color(0xFF005975),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD4F1F8),
    onSecondaryContainer = Color(0xFF073C4B),
    background = Color(0xFFDCEFEB),
    onBackground = Color(0xFF0B2829),
    surface = Color(0xFFFCFFFE),
    onSurface = Color(0xFF0B2829),
    surfaceVariant = Color(0xFFDEEFEB),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5FCFA),
    surfaceContainer = Color(0xFFEDF8F5),
    surfaceContainerHigh = Color(0xFFE1F2EF),
    surfaceContainerHighest = Color(0xFFD2EAE5),
    onSurfaceVariant = Color(0xFF233F43),
    outline = Color(0xFF4F716E),
    outlineVariant = Color(0xFF82ABA3),
    inverseSurface = Color(0xFF143D38),
    inverseOnSurface = Color(0xFFF3FFFA),
    inversePrimary = Color(0xFF85EDC5),
    error = Color(0xFF94253D),
    errorContainer = Color(0xFFFDE5E8),
    onErrorContainer = Color(0xFF630E23),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7CFFCD),
    onPrimary = Color(0xFF00291C),
    primaryContainer = Color(0xFF065D40),
    onPrimaryContainer = Color(0xFFBCFFE1),
    secondary = Color(0xFF6AF6FF),
    secondaryContainer = Color(0xFF00525C),
    onSecondaryContainer = Color(0xFFD3FCFF),
    background = Color(0xFF001411),
    onBackground = Color(0xFFF5FFFA),
    surface = Color(0xFF042D27),
    onSurface = Color(0xFFF5FFFA),
    surfaceVariant = Color(0xFF17493F),
    surfaceContainerLowest = Color(0xFF000E0C),
    surfaceContainerLow = Color(0xFF04231E),
    surfaceContainer = Color(0xFF09382F),
    surfaceContainerHigh = Color(0xFF0B4236),
    surfaceContainerHighest = Color(0xFF1B5148),
    onSurfaceVariant = Color(0xFFD5F0E7),
    outline = Color(0xFF7BB5A2),
    outlineVariant = Color(0xFF396E64),
    error = Color(0xFFFFB3B2),
    errorContainer = Color(0xFF6C2229),
    onErrorContainer = Color(0xFFFFDAD9),
)

/** Glass sits above the Material surfaces. Keep its lighting and lens colors in the same palette. */
internal class GlassPalette(
    val colors: ColorScheme,
    val topGlow: Color,
    val bottomGlow: Color,
    val action: List<Color>,
    val actionGlint: Color,
    val railTop: Color,
    val railBottom: Color,
    val lens: Color,
    val band: Color = Color.White,
    val rim: Color = Color.White,
    val flare: Color = Color.White,
    val lensEdge: Color = colors.primary,
    val download: Color = colors.primary,
    val disabledInk: Color = colors.onSurfaceVariant,
    val disabledFill: Color = colors.surfaceVariant,
) {
    val actionGloss = Color.White.copy(alpha = 0.09f)

    companion object {
        const val LENS_BACKDROP_ALPHA = 0.22f
        const val GRAPH_BASELINE_ALPHA = 0.70f
        val lightWarning = Color(0xFF784300)
    }
}

// Keep the original emerald color stops, including the green download graph in night mode.
private val emeraldLight = GlassPalette(
    colors = LightColors,
    topGlow = Color(0xFF92E8CD).copy(alpha = 0.53f),
    bottomGlow = Color(0xFF7ED9DF).copy(alpha = 0.36f),
    action = listOf(Color(0xFF006950), Color(0xFF00563F), Color(0xFF004D3A), Color(0xFF006349)),
    actionGlint = Color(0xFF63FFD1).copy(alpha = 0.065f),
    disabledInk = Color(0xFF48625F), disabledFill = Color(0xFFDDE9E7),
    railTop = Color(0xFFFBFFFE).copy(alpha = 0.90f),
    railBottom = Color(0xFFD9F1EC).copy(alpha = 0.92f),
    lens = Color(0xFF89E9C9),
)

private val emeraldDark = GlassPalette(
    colors = DarkColors,
    topGlow = Color(0xFF129765).copy(alpha = 0.53f),
    bottomGlow = Color(0xFF129765).copy(alpha = 0.36f),
    action = listOf(Color(0xFF46F299), Color(0xFF078950), Color(0xFF00532E), Color(0xFF007242), Color(0xFF32F596)),
    actionGlint = Color(0xFF5AFFAA),
    railTop = Color(0xFF145C47).copy(alpha = 0.85f),
    railBottom = Color(0xFF00271F).copy(alpha = 0.83f),
    lens = Color(0xFF006341), band = Color(0xFF00CF9D), rim = Color(0xFF47FFC2),
    flare = Color(0xFF6DFFBB), lensEdge = Color(0xFFBDFFDC), download = Color(0xFF79FF99),
)

private fun daylight(
    base: Color, ink: Color, primary: Color, secondary: Color,
    glow: Color, reflection: Color, lens: Color,
): GlassPalette {
    val surface = lerp(base, Color.White, 0.89f)
    val colors = LightColors.copy(
        primary = primary, onPrimaryContainer = lerp(primary, ink, 0.62f),
        primaryContainer = lerp(lens, Color.White, 0.58f), surfaceTint = primary,
        secondary = secondary, secondaryContainer = lerp(reflection, Color.White, 0.56f),
        onSecondaryContainer = lerp(secondary, ink, 0.62f),
        background = base, onBackground = ink, surface = surface, onSurface = ink,
        surfaceVariant = lerp(base, ink, 0.04f), onSurfaceVariant = lerp(ink, base, 0.13f),
        surfaceContainerLow = lerp(base, Color.White, 0.72f),
        surfaceContainer = lerp(base, Color.White, 0.46f),
        surfaceContainerHigh = base, surfaceContainerHighest = lerp(base, lens, 0.34f),
        outline = lerp(ink, base, 0.39f), outlineVariant = lerp(ink, base, 0.61f),
        inverseSurface = ink, inverseOnSurface = surface, inversePrimary = lens,
    )
    return GlassPalette(
        colors = colors, topGlow = glow.copy(alpha = 0.53f), bottomGlow = reflection.copy(alpha = 0.36f),
        action = listOf(lerp(primary, glow, 0.10f), primary, lerp(primary, ink, 0.28f), primary),
        actionGlint = lens.copy(alpha = 0.065f),
        railTop = surface.copy(alpha = 0.90f), railBottom = base.copy(alpha = 0.92f), lens = lens,
    )
}

private fun night(
    base: Color, surface: Color, primary: Color, secondary: Color,
    glow: Color, reflection: Color, lens: Color,
): GlassPalette {
    val ink = lerp(primary, Color.White, 0.91f)
    val colors = DarkColors.copy(
        primary = primary, onPrimary = base, primaryContainer = lens, onPrimaryContainer = ink,
        surfaceTint = primary, secondary = secondary, onSecondary = base,
        secondaryContainer = lerp(surface, secondary, 0.22f), onSecondaryContainer = ink,
        background = base, onBackground = ink, surface = surface, onSurface = ink,
        surfaceVariant = lerp(surface, primary, 0.22f), onSurfaceVariant = lerp(ink, primary, 0.20f),
        surfaceContainerLowest = lerp(base, Color.Black, 0.26f),
        surfaceContainerLow = lerp(base, surface, 0.68f),
        surfaceContainer = lerp(surface, primary, 0.06f),
        surfaceContainerHigh = lerp(surface, primary, 0.12f),
        surfaceContainerHighest = lerp(surface, primary, 0.20f),
        outline = lerp(primary, ink, 0.26f), outlineVariant = lerp(surface, primary, 0.40f),
        inverseSurface = ink, inverseOnSurface = base, inversePrimary = lens,
    )
    return GlassPalette(
        colors = colors, topGlow = glow.copy(alpha = 0.44f), bottomGlow = reflection.copy(alpha = 0.32f),
        action = listOf(primary, lerp(lens, glow, 0.45f), lerp(lens, base, 0.22f), lens, glow),
        actionGlint = primary, railTop = colors.surfaceContainerHigh.copy(alpha = 0.87f),
        railBottom = colors.surfaceContainerLow.copy(alpha = 0.86f), lens = lens,
        band = glow, rim = primary, flare = primary, lensEdge = lerp(primary, ink, 0.52f),
    )
}

private val sapphireLight = daylight(
    base = Color(0xFFE2EDFF), ink = Color(0xFF081E40), primary = Color(0xFF043F99),
    secondary = Color(0xFF513599), glow = Color(0xFFA1D4FF), reflection = Color(0xFFC9BBFF),
    lens = Color(0xFF9CCCFF),
)
private val sapphireDark = night(
    base = Color(0xFF020D26), surface = Color(0xFF091D45), primary = Color(0xFF75D6FF),
    secondary = Color(0xFFC0A7FF), glow = Color(0xFF006FFF), reflection = Color(0xFF243BFA),
    lens = Color(0xFF0646C2),
)
private val pearlLight = daylight(
    base = Color(0xFFEEEBFF), ink = Color(0xFF24193E), primary = Color(0xFF503392),
    secondary = Color(0xFF035879), glow = Color(0xFFCBC5FF), reflection = Color(0xFFA8DEFF),
    lens = Color(0xFFC8BCFA),
)
private val pearlDark = night(
    base = Color(0xFF100F26), surface = Color(0xFF272344), primary = Color(0xFFDAC7FF),
    secondary = Color(0xFF9CE4FF), glow = Color(0xFF956CF9), reflection = Color(0xFF619BE5),
    lens = Color(0xFF5941A3),
)
private val amberLight = daylight(
    base = Color(0xFFFFECD9), ink = Color(0xFF311D16), primary = Color(0xFF803300),
    secondary = Color(0xFF872349), glow = Color(0xFFFFBE83), reflection = Color(0xFFFFBBAA),
    lens = Color(0xFFFFBC81),
)
private val amberDark = night(
    base = Color(0xFF180F11), surface = Color(0xFF34201D), primary = Color(0xFFFFBE79),
    secondary = Color(0xFFFFABBA), glow = Color(0xFFEF7529), reflection = Color(0xFFB45731),
    lens = Color(0xFF8A3606),
)

internal fun GlassStyle.palette(dark: Boolean) = when (this) {
    GlassStyle.EMERALD -> if (dark) emeraldDark else emeraldLight
    GlassStyle.SAPPHIRE -> if (dark) sapphireDark else sapphireLight
    GlassStyle.PEARL -> if (dark) pearlDark else pearlLight
    GlassStyle.AMBER -> if (dark) amberDark else amberLight
}

internal val LocalGlass = staticCompositionLocalOf { emeraldLight }
internal val LocalAppearance = staticCompositionLocalOf { Appearance() }

@Composable
fun TgProxyTheme(appearance: Appearance = Appearance(), content: @Composable () -> Unit) {
    val glass = appearance.style.palette(appearance.theme.isDark(isSystemInDarkTheme()))
    CompositionLocalProvider(LocalGlass provides glass, LocalAppearance provides appearance) {
        MaterialTheme(colorScheme = glass.colors, typography = Typography(), content = content)
    }
}

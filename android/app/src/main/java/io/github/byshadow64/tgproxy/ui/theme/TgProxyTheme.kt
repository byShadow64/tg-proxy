package io.github.byshadow64.tgproxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal val LightColors = lightColorScheme(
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

/** Light glass uses translucent layers in addition to the opaque Material color roles. */
internal object LightGlass {
    val topGlow = Color(0xFF92E8CD).copy(alpha = 0.53f)
    val bottomGlow = Color(0xFF7ED9DF).copy(alpha = 0.36f)
    val action = listOf(Color(0xFF006950), Color(0xFF00563F), Color(0xFF004D3A), Color(0xFF006349))
    val actionGloss = Color.White.copy(alpha = 0.09f)
    val actionGlint = Color(0xFF63FFD1).copy(alpha = 0.065f)
    val disabledInk = Color(0xFF48625F)
    val disabledFill = Color(0xFFDDE9E7)
    val warning = Color(0xFF784300)
    val railTop = Color(0xFFFBFFFE).copy(alpha = 0.90f)
    val railBottom = Color(0xFFD9F1EC).copy(alpha = 0.92f)
    val lens = Color(0xFF89E9C9)
    const val LENS_BACKDROP_ALPHA = 0.22f
    const val GRAPH_BASELINE_ALPHA = 0.70f
}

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

@Composable
fun TgProxyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = Typography(),
        content = content,
    )
}

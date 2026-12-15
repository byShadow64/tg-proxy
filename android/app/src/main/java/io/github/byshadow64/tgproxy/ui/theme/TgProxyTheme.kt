package io.github.byshadow64.tgproxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF006442),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB7F6DF),
    onPrimaryContainer = Color(0xFF003B29),
    secondary = Color(0xFF006473),
    secondaryContainer = Color(0xFFC1F3F4),
    onSecondaryContainer = Color(0xFF003E47),
    background = Color(0xFFE6F7F6),
    onBackground = Color(0xFF081E24),
    surface = Color(0xFFF9FFFF),
    onSurface = Color(0xFF081E24),
    surfaceVariant = Color(0xFFD3EFE9),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0FCFA),
    surfaceContainer = Color(0xFFE8F7F5),
    surfaceContainerHigh = Color(0xFFD8F4EB),
    surfaceContainerHighest = Color(0xFFCEEAE6),
    onSurfaceVariant = Color(0xFF223D43),
    outline = Color(0xFF52766E),
    outlineVariant = Color(0xFFA3C8BF),
    error = Color(0xFFAD343A),
    errorContainer = Color(0xFFFFDAD9),
    onErrorContainer = Color(0xFF680D18),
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

@Composable
fun TgProxyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = Typography(),
        content = content,
    )
}

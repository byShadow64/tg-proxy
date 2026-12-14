package io.github.byshadow64.tgproxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF006C5A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFBEF6E5),
    onPrimaryContainer = Color(0xFF073E35),
    secondary = Color(0xFF30668A),
    secondaryContainer = Color(0xFFDDECF8),
    onSecondaryContainer = Color(0xFF173750),
    background = Color(0xFFEAF1F9),
    onBackground = Color(0xFF112838),
    surface = Color(0xFFFCFEFF),
    onSurface = Color(0xFF112838),
    surfaceVariant = Color(0xFFE4EDF7),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F7FD),
    surfaceContainer = Color(0xFFE8F0F8),
    surfaceContainerHigh = Color(0xFFE4EFF8),
    surfaceContainerHighest = Color(0xFFD8E6F3),
    onSurfaceVariant = Color(0xFF415569),
    outline = Color(0xFF647D93),
    outlineVariant = Color(0xFFBFCFDE),
    error = Color(0xFFAD343A),
    errorContainer = Color(0xFFFFDAD9),
    onErrorContainer = Color(0xFF680D18),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF60ECC5),
    onPrimary = Color(0xFF032F2C),
    primaryContainer = Color(0xFF134C48),
    onPrimaryContainer = Color(0xFFAEF7E5),
    secondary = Color(0xFF92C9FD),
    secondaryContainer = Color(0xFF203C50),
    onSecondaryContainer = Color(0xFFE0F2FF),
    background = Color(0xFF080F1D),
    onBackground = Color(0xFFF0F7FF),
    surface = Color(0xFF112137),
    onSurface = Color(0xFFF0F7FF),
    surfaceVariant = Color(0xFF293D54),
    surfaceContainerLowest = Color(0xFF070E18),
    surfaceContainerLow = Color(0xFF101D2E),
    surfaceContainer = Color(0xFF17293E),
    surfaceContainerHigh = Color(0xFF1B3046),
    surfaceContainerHighest = Color(0xFF293D54),
    onSurfaceVariant = Color(0xFFB9CCDF),
    outline = Color(0xFF839FB7),
    outlineVariant = Color(0xFF39536A),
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

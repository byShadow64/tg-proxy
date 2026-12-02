package io.github.byshadow64.tgproxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF00695F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFC9F2EB),
    onPrimaryContainer = Color(0xFF003F38),
    secondary = Color(0xFF52676D),
    secondaryContainer = Color(0xFFE0EDF0),
    onSecondaryContainer = Color(0xFF203940),
    background = Color(0xFFEEF5F7),
    onBackground = Color(0xFF17272E),
    surface = Color(0xFFFCFEFE),
    onSurface = Color(0xFF17272E),
    surfaceVariant = Color(0xFFE6EFF1),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F7F9),
    surfaceContainer = Color(0xFFEAF2F4),
    surfaceContainerHigh = Color(0xFFE4EEF1),
    surfaceContainerHighest = Color(0xFFDDE9ED),
    onSurfaceVariant = Color(0xFF465C65),
    outline = Color(0xFF68818B),
    outlineVariant = Color(0xFFC1D2D8),
    error = Color(0xFFAD343A),
    errorContainer = Color(0xFFFFDAD9),
    onErrorContainer = Color(0xFF680D18),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF80E4D2),
    onPrimary = Color(0xFF003B31),
    primaryContainer = Color(0xFF154D45),
    onPrimaryContainer = Color(0xFFB5F5E1),
    secondary = Color(0xFFADCCD4),
    secondaryContainer = Color(0xFF263F49),
    onSecondaryContainer = Color(0xFFD9EDF0),
    background = Color(0xFF10191E),
    onBackground = Color(0xFFECF5F6),
    surface = Color(0xFF19262D),
    onSurface = Color(0xFFECF5F6),
    surfaceVariant = Color(0xFF344851),
    surfaceContainerLowest = Color(0xFF0C1519),
    surfaceContainerLow = Color(0xFF152127),
    surfaceContainer = Color(0xFF1E2C34),
    surfaceContainerHigh = Color(0xFF273943),
    surfaceContainerHighest = Color(0xFF344851),
    onSurfaceVariant = Color(0xFFB5C9CE),
    outline = Color(0xFF8DA8B1),
    outlineVariant = Color(0xFF465F69),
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

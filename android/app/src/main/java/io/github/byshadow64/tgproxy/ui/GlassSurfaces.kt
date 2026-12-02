package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.glassAtmosphere(): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.42f
    val base = colors.background
    val cool = if (dark) Color(0xFF2C5673) else Color(0xFF9AB9D2)
    val accent = if (dark) Color(0xFF28685D) else Color(0xFF8ACDBE)
    return drawWithCache {
        val span = maxOf(size.width, size.height, 1f)
        val top = Brush.radialGradient(
            listOf(accent.copy(alpha = if (dark) 0.40f else 0.47f), accent.copy(alpha = 0f)),
            center = Offset(0.12f * size.width, 0.10f * size.height),
            radius = span * 0.72f,
        )
        val bottom = Brush.radialGradient(
            listOf(cool.copy(alpha = if (dark) 0.33f else 0.37f), cool.copy(alpha = 0f)),
            center = Offset(0.91f * size.width, 0.91f * size.height),
            radius = span * 0.62f,
        )
        onDrawBehind {
            drawRect(base)
            drawRect(top)
            drawRect(bottom)
        }
    }
}

@Composable
internal fun Modifier.glassSurface(
    radius: Dp = 24.dp,
    tint: Color = Color.Unspecified,
    inset: Boolean = false,
    modal: Boolean = false,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.42f
    val base = if (inset) colors.surfaceContainerHigh else colors.surface
    val body = if (tint == Color.Unspecified) base else lerp(base, tint, if (dark) 0.18f else 0.13f)
    val shape = RoundedCornerShape(radius)
    return clip(shape).drawWithCache {
        if (size.width <= 0f || size.height <= 0f) return@drawWithCache onDrawWithContent { drawContent() }
        val corner = CornerRadius(radius.toPx().coerceAtMost(size.minDimension / 2f))
        val opacity = when {
            modal -> 1f
            inset -> if (dark) 0.82f else 0.80f
            else -> if (dark) 0.72f else 0.79f
        }
        val fill = Brush.verticalGradient(
            colors = listOf(
                lerp(body, Color.White, if (dark) 0.055f else 0.30f).copy(alpha = opacity),
                body.copy(alpha = opacity),
                lerp(body, if (dark) Color.Black else colors.background, 0.12f).copy(alpha = opacity),
            ),
            endY = size.height,
        )
        val specular = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = if (dark) 0.08f else 0.51f), Color.White.copy(alpha = 0f)),
            center = Offset(size.width * 0.23f, 0f),
            radius = maxOf(size.width * 0.58f, 1f),
        )
        val rim = Brush.linearGradient(
            0f to Color.White.copy(alpha = if (dark) 0.32f else 0.83f),
            0.32f to Color.White.copy(alpha = if (dark) 0.16f else 0.66f),
            0.68f to colors.outline.copy(alpha = if (dark) 0.24f else 0.21f),
            1f to colors.outline.copy(alpha = if (dark) 0.36f else 0.29f),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
        val line = 1.dp.toPx().coerceAtMost(size.minDimension)
        val edgeInset = line / 2
        val edge = Offset(edgeInset, edgeInset)
        val edgeSize = Size(size.width - line, size.height - line)
        val edgeCorner = CornerRadius((corner.x - edgeInset).coerceAtLeast(0f))
        onDrawWithContent {
            drawRoundRect(fill, cornerRadius = corner)
            drawRoundRect(specular, cornerRadius = corner)
            drawContent()
            drawRoundRect(rim, topLeft = edge, size = edgeSize, cornerRadius = edgeCorner, style = Stroke(line))
        }
    }
}

@Composable
internal fun GlassPanel(
    modifier: Modifier = Modifier,
    radius: Dp = 24.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Column(modifier.glassSurface(radius), content = content)
    }
}

@Composable
internal fun GlassAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        title = title,
        text = text,
        modifier = modifier.glassSurface(28.dp, modal = true),
        shape = RoundedCornerShape(28.dp),
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
    )
}

@Composable
internal fun glassFieldColors(): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val fill = colors.surfaceContainerHigh.copy(alpha = 0.53f)
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = fill,
        unfocusedContainerColor = fill,
        disabledContainerColor = fill.copy(alpha = 0.23f),
        errorContainerColor = fill,
        unfocusedBorderColor = colors.outline,
    )
}

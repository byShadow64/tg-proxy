package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
    val mint = if (dark) Color(0xFF129765) else Color(0xFF85EAD2)
    val jade = if (dark) Color(0xFF00CF9D) else Color.White
    // Static light behind the entire window. Nothing here requests animation
    // frames or samples a full-screen blur when the proxy is idle.
    return drawWithCache {
        val span = size.maxDimension.coerceAtLeast(1f)
        val top = Brush.radialGradient(
            listOf(mint.copy(alpha = 0.53f), mint.copy(alpha = 0f)),
            center = Offset(0.26f * size.width, -0.07f * size.height),
            radius = span * 0.38f,
        )
        val bottom = Brush.radialGradient(
            listOf(mint.copy(alpha = 0.36f), mint.copy(alpha = 0f)),
            center = Offset(0.85f * size.width, size.height),
            radius = span * 0.48f,
        )
        val clear = jade.copy(alpha = 0f)
        val light = jade.copy(alpha = if (dark) 0.20f else 0.64f)
        val bands = Brush.linearGradient(
            0.08f to clear, 0.22f to light, 0.24f to clear,
            0.66f to clear, 0.76f to light, 0.79f to clear,
            0.855f to clear, 0.905f to light, 0.917f to clear,
            start = Offset.Zero,
            end = Offset(span * 0.52f, span * 0.92f),
        )
        onDrawBehind {
            drawRect(base)
            drawRect(top)
            drawRect(bottom)
            drawRect(bands)
        }
    }
}

@Composable
internal fun Modifier.glassSurface(
    radius: Dp = 22.dp,
    tint: Color = Color.Unspecified,
    inset: Boolean = false,
    modal: Boolean = false,
    primaryAction: Boolean = false,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.42f
    val base = if (inset) colors.surfaceContainerHigh else colors.surface
    val body = if (tint == Color.Unspecified) base else lerp(base, tint, if (dark) 0.10f else 0.08f)
    val highlight = when {
        primaryAction -> Color(0xFF5AFFAA)
        !dark -> Color.White
        tint != Color.Unspecified -> tint
        else -> Color(0xFF47FFC2)
    }
    return clip(RoundedCornerShape(radius)).drawWithCache {
        if (size.minDimension <= 0f) return@drawWithCache onDrawWithContent { drawContent() }
        val opacity = when {
            modal -> 1f
            inset -> 0.78f
            dark -> 0.61f
            else -> 0.66f
        }
        val fill = if (primaryAction) {
            Brush.verticalGradient(
                0f to Color(0xFF46F299), 0.17f to Color(0xFF078950),
                0.51f to Color(0xFF00532E), 0.83f to Color(0xFF007242),
                1f to Color(0xFF32F596),
            )
        } else {
            Brush.verticalGradient(
                0f to lerp(body, Color.White, if (dark) 0.12f else 0.6f).copy(alpha = opacity),
                0.16f to body.copy(alpha = opacity),
                0.78f to lerp(body, if (dark) Color.Black else colors.background, 0.24f).copy(alpha = opacity),
                1f to body.copy(alpha = opacity),
            )
        }
        val gloss = Brush.radialGradient(
            listOf(Color.White.copy(alpha = if (dark || primaryAction) 0.29f else 0.84f),
                Color.White.copy(alpha = 0f)),
            Offset(size.width * 0.14f, 0f),
            (size.minDimension * 0.65f).coerceAtMost(54.dp.toPx()),
        )
        val caustic = Brush.radialGradient(
            listOf(highlight.copy(alpha = if (dark || primaryAction) 0.48f else 0.87f),
                highlight.copy(alpha = 0f)),
            Offset(size.width * 0.96f, size.height * 1.03f),
            (size.minDimension * 0.69f).coerceAtMost(78.dp.toPx()),
        )
        val white = Color.White
        val edgeColor = if (dark || primaryAction) highlight else white
        val rim = Brush.linearGradient(
            0f to white, 0.10f to white.copy(alpha = 0.89f),
            0.30f to edgeColor.copy(alpha = if (dark) 0.37f else 0.87f),
            0.68f to edgeColor.copy(alpha = if (dark) 0.20f else 0.60f),
            0.89f to edgeColor.copy(alpha = 0.81f), 1f to white,
            start = Offset.Zero, end = Offset(size.width, size.height),
        )
        val line = (if (primaryAction) 1.25.dp else 0.9.dp).toPx().coerceAtMost(size.minDimension)
        val edge = Offset(line / 2f, line / 2f)
        val edgeSize = Size(size.width - line, size.height - line)
        val corner = CornerRadius((radius.toPx().coerceAtMost(size.minDimension / 2f) - edge.x).coerceAtLeast(0f))
        val outline = Stroke(line)
        onDrawWithContent {
            drawRect(fill)
            drawRect(gloss)
            drawRect(caustic)
            drawContent()
            drawRoundRect(rim, topLeft = edge, size = edgeSize, cornerRadius = corner, style = outline)
        }
    }
}

/** Keep Material ripple, touch target and disabled semantics under the glass treatment. */
@Composable
internal fun GlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val radius = 16.dp
    val shape = RoundedCornerShape(radius)
    val surface = if (enabled) modifier.glassSurface(radius, inset = true, primaryAction = primary) else modifier
    Button(
        onClick = onClick, enabled = enabled, shape = shape,
        modifier = surface.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = if (primary) Color.White else colors.onSurface,
            disabledContentColor = colors.onSurface.copy(alpha = 0.58f),
            disabledContainerColor = colors.onSurface.copy(alpha = 0.08f),
        ),
        elevation = null,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        content = content,
    )
}

@Composable
internal fun GlassPanel(
    modifier: Modifier = Modifier,
    radius: Dp = 22.dp,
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
    val fill = colors.surfaceContainerHigh.copy(alpha = 0.42f)
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = fill,
        unfocusedContainerColor = fill,
        disabledContainerColor = fill.copy(alpha = 0.23f),
        errorContainerColor = fill,
        unfocusedBorderColor = colors.outline,
    )
}

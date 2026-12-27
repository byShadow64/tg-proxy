package io.github.byshadow64.tgproxy.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.byshadow64.tgproxy.ui.theme.LocalGlass

@Composable
internal fun Modifier.glassAtmosphere(): Modifier {
    val colors = MaterialTheme.colorScheme
    val base = colors.background
    val glass = LocalGlass.current
    val topGlow = glass.topGlow
    val bottomGlow = glass.bottomGlow
    // Static light behind the entire window. Nothing here requests animation
    // frames or samples a full-screen blur when the proxy is idle.
    return drawWithCache {
        val span = size.maxDimension.coerceAtLeast(1f)
        val top = Brush.radialGradient(
            listOf(topGlow, topGlow.copy(alpha = 0f)),
            center = Offset(0.26f * size.width, -0.07f * size.height),
            radius = span * 0.38f,
        )
        val bottom = Brush.radialGradient(
            listOf(bottomGlow, bottomGlow.copy(alpha = 0f)),
            center = Offset(0.85f * size.width, size.height),
            radius = span * 0.48f,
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
    radius: Dp = 22.dp,
    tint: Color = Color.Unspecified,
    inset: Boolean = false,
    modal: Boolean = false,
    primaryAction: Boolean = false,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.42f
    val base = if (inset) colors.surfaceContainerHigh else colors.surface
    val glass = LocalGlass.current
    val accent = if (tint == Color.Unspecified) colors.outline else tint
    val body = if (tint == Color.Unspecified) base else lerp(base, tint, if (dark) 0.075f else 0.045f)
    return clip(RoundedCornerShape(radius)).drawWithCache {
        if (size.minDimension <= 0f) return@drawWithCache onDrawWithContent { drawContent() }
        val opacity = when {
            modal -> 1f
            inset -> 0.90f
            dark -> 0.78f
            else -> 0.86f
        }
        val fill = if (primaryAction) Brush.verticalGradient(glass.action) else Brush.linearGradient(
            listOf(
                lerp(body, Color.White, if (dark) 0.025f else 0.14f).copy(alpha = opacity),
                body.copy(alpha = opacity),
            ),
            start = Offset.Zero, end = Offset(size.width * 0.65f, size.height),
        )
        val rim = Brush.linearGradient(
            0f to Color.White.copy(alpha = if (dark || primaryAction) 0.24f else 0.97f),
            0.4f to accent.copy(alpha = if (dark) 0.19f else 0.14f),
            1f to accent.copy(alpha = if (dark) 0.28f else 0.24f),
            start = Offset.Zero, end = Offset(size.width, size.height),
        )
        val line = 0.8.dp.toPx().coerceIn(1f, size.minDimension)
        val edge = Offset(line / 2f, line / 2f)
        val edgeSize = Size(size.width - line, size.height - line)
        val corner = CornerRadius((radius.toPx().coerceAtMost(size.minDimension / 2f) - edge.x).coerceAtLeast(0f))
        val outline = Stroke(line)
        onDrawWithContent {
            drawRect(fill)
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
    val glass = LocalGlass.current
    val radius = 14.dp
    val shape = RoundedCornerShape(radius)
    val surface = if (enabled) modifier.glassSurface(radius, inset = true, primaryAction = primary)
        else modifier
    Button(
        onClick = onClick, enabled = enabled, shape = shape,
        modifier = surface.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = if (primary) colors.onPrimary else colors.onSurface,
            disabledContentColor = glass.disabledInk,
            disabledContainerColor = glass.disabledFill,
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
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) {
    val resources = LocalResources.current
    fun localized(content: @Composable () -> Unit): @Composable () -> Unit =
        { CompositionLocalProvider(LocalResources provides resources, content = content) }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = localized(confirmButton),
        dismissButton = dismissButton?.let(::localized),
        title = title?.let(::localized),
        text = text?.let(::localized),
        modifier = modifier.glassSurface(28.dp, modal = true),
        shape = RoundedCornerShape(28.dp),
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
    )
}

@Composable
internal fun glassFieldColors(): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = colors.surfaceContainerLowest,
        unfocusedContainerColor = colors.surfaceContainerLow,
        disabledContainerColor = glass.disabledFill,
        disabledTextColor = glass.disabledInk,
        disabledLabelColor = glass.disabledInk,
        disabledBorderColor = colors.outlineVariant,
        errorContainerColor = colors.errorContainer,
        unfocusedBorderColor = colors.outline,
        unfocusedLabelColor = colors.onSurfaceVariant,
        focusedLabelColor = colors.primary,
    )
}

@Composable
internal fun SwitchRow(label: String, tag: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).testTag(tag)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.titleSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else LocalGlass.current.disabledInk)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

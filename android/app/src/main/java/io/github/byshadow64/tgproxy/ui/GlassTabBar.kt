package io.github.byshadow64.tgproxy.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun GlassTabBar(
    labels: List<String>,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    lensBackdrop: @Composable (Modifier) -> Unit = {},
    railBackdrop: @Composable (Modifier) -> Unit = {},
    pagePosition: (() -> Float)? = null,
    icon: @Composable (Int) -> Unit,
) {
    if (labels.isEmpty()) return
    val selected = selectedTab.coerceIn(labels.indices)
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.4f
    val railShape = remember { RoundedCornerShape(percent = 50) }
    val tabShape = remember { RoundedCornerShape(24.dp) }
    val interactions = remember(labels.size) { List(labels.size) { MutableInteractionSource() } }
    val pressed by interactions[selected].collectIsPressedAsState()
    val lensPressure = animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "Tab lens pressure",
    )
    val animatedPosition = if (pagePosition == null) {
        animateFloatAsState(
            targetValue = selected.toFloat(),
            animationSpec = tween(300, easing = FastOutSlowInEasing),
            label = "Tab lens slide",
        )
    } else null

    val railTint = Brush.verticalGradient(
        listOf(
            if (dark) colors.surfaceContainerHigh.copy(alpha = 0.66f) else colors.surface.copy(alpha = 0.78f),
            if (dark) colors.surface.copy(alpha = 0.70f) else colors.surfaceVariant.copy(alpha = 0.71f),
        ),
    )
    val railEdge = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.33f else 0.90f),
            colors.outline.copy(alpha = 0.21f),
            colors.outline.copy(alpha = 0.45f),
        ),
    )
    val lensTint = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.18f else 0.63f),
            colors.surface.copy(alpha = 0.12f),
            colors.primary.copy(alpha = if (dark) 0.22f else 0.15f),
        ),
    )
    Box(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 14.dp, end = 14.dp, top = 5.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.widthIn(max = 480.dp)
                .fillMaxWidth()
                .shadow(8.dp, railShape, clip = false)
                .clip(railShape)
                .pointerInput(Unit) {
                    // The lens floats above page content. Rim touches belong to the rail.
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                }
                .border(1.dp, railEdge, railShape),
        ) {
            railBackdrop(Modifier.matchParentSize().clip(railShape))
            Box(Modifier.matchParentSize().background(railTint))
            Box(Modifier.fillMaxWidth().padding(4.dp)) {
                Layout(
                    modifier = Modifier.matchParentSize(),
                    content = {
                        Box(Modifier.clip(railShape)) {
                            lensBackdrop(Modifier.matchParentSize().clip(railShape))
                            Box(Modifier.matchParentSize()
                                .background(colors.surface.copy(alpha = if (dark) 0.28f else 0.20f))
                                .background(lensTint).lensRim(dark))
                        }
                    },
                ) { measurables, constraints ->
                    val slotWidth = constraints.maxWidth / labels.size.toFloat()
                    val position = (pagePosition?.invoke() ?: animatedPosition?.value ?: selected.toFloat())
                        .coerceIn(0f, labels.lastIndex.toFloat())
                    val betweenTabs = sin((position - floor(position)) * PI).toFloat()
                    val pressure = lensPressure.value
                    val width = (slotWidth * (1f + 0.13f * betweenTabs - 0.035f * pressure) - 3.dp.toPx())
                        .roundToInt().coerceIn(0, constraints.maxWidth)
                    val height = (constraints.maxHeight * (1f - 0.07f * pressure)).roundToInt()
                    val lens = measurables.single().measure(Constraints.fixed(width, height))
                    val left = (slotWidth * (position + 0.5f) - width * 0.5f).roundToInt()
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        lens.placeRelative(left, (constraints.maxHeight - height) / 2)
                    }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
                    labels.forEachIndexed { index, label ->
                        val tint by animateColorAsState(
                            if (index == selected) colors.primary else colors.onSurfaceVariant,
                            animationSpec = tween(180),
                            label = "Tab foreground",
                        )
                        Column(
                            Modifier.weight(1f)
                                .fillMaxHeight()
                                .heightIn(min = 54.dp)
                                .testTag("nav_$index")
                                .clip(tabShape)
                                .selectable(
                                    selected = index == selected,
                                    interactionSource = interactions[index],
                                    indication = ripple(color = colors.primary),
                                    role = Role.Tab,
                                    onClick = { onTabSelected(index) },
                                )
                                .padding(horizontal = 3.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                        ) {
                            CompositionLocalProvider(LocalContentColor provides tint) { icon(index) }
                            Text(
                                text = label,
                                modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.labelSmall,
                                color = tint,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.lensRim(dark: Boolean) = drawWithCache {
    val white = Color.White
    val cyan = Color(0xFF92E2EE)
    val violet = Color(0xFFBDAAF4)
    val strokeWidth = 1.15.dp.toPx()
    val inset = strokeWidth / 2
    val rim = Brush.sweepGradient(
        0.00f to cyan.copy(alpha = 0.68f),
        0.19f to violet.copy(alpha = 0.46f),
        0.38f to white.copy(alpha = 0.28f),
        0.59f to cyan.copy(alpha = 0.56f),
        0.77f to white.copy(alpha = if (dark) 0.82f else 0.96f),
        1.00f to cyan.copy(alpha = 0.68f),
        center = Offset(size.width / 2, size.height / 2),
    )
    val glint = Path().apply {
        moveTo(size.width * 0.13f, size.height * 0.21f)
        cubicTo(
            size.width * 0.26f, size.height * 0.045f,
            size.width * 0.53f, size.height * 0.04f,
            size.width * 0.79f, size.height * 0.15f,
        )
    }
    val reflected = Path().apply {
        moveTo(size.width * 0.27f, size.height * 0.90f)
        cubicTo(
            size.width * 0.50f, size.height * 0.97f,
            size.width * 0.78f, size.height * 0.98f,
            size.width * 0.90f, size.height * 0.77f,
        )
    }
    val topLight = Brush.horizontalGradient(
        listOf(white.copy(alpha = 0f), white.copy(alpha = if (dark) 0.58f else 0.88f), white.copy(alpha = 0f)),
    )
    val bottomLight = Brush.horizontalGradient(
        listOf(cyan.copy(alpha = 0f), cyan.copy(alpha = 0.40f), violet.copy(alpha = 0.34f)),
    )
    onDrawBehind {
        drawRoundRect(
            brush = rim,
            topLeft = Offset(inset, inset),
            size = Size((size.width - strokeWidth).coerceAtLeast(0f), (size.height - strokeWidth).coerceAtLeast(0f)),
            cornerRadius = CornerRadius((size.minDimension / 2 - inset).coerceAtLeast(0f)),
            style = Stroke(strokeWidth),
        )
        drawPath(glint, topLight, style = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round))
        drawPath(reflected, bottomLight, style = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round))
    }
}

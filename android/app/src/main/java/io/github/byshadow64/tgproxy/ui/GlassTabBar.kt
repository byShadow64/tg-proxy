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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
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
    val tabShape = remember { RoundedCornerShape(20.dp) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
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
    val position = {
        (pagePosition?.invoke() ?: animatedPosition?.value ?: selected.toFloat())
            .coerceIn(0f, labels.lastIndex.toFloat())
    }
    val movement = {
        val page = position()
        sin((page - floor(page)) * PI).toFloat().coerceIn(0f, 1f)
    }
    val center = { (position() + 0.5f) / labels.size }
    val width = { (0.987f + 0.22f * movement() - 0.035f * lensPressure.value) / labels.size }
    val selectedTint = if (dark) lerp(colors.primary, Color.White, 0.15f) else colors.primary

    val railTint = Brush.verticalGradient(
        listOf(
            if (dark) Color(0xFF383D3A).copy(alpha = 0.64f) else Color(0xFFF8FAF8).copy(alpha = 0.72f),
            if (dark) Color(0xFF272B28).copy(alpha = 0.70f) else Color(0xFFE3E8E4).copy(alpha = 0.70f),
        ),
    )
    val railEdge = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.33f else 0.88f),
            colors.outline.copy(alpha = if (dark) 0.21f else 0.24f),
            Color.White.copy(alpha = if (dark) 0.23f else 0.65f),
        ),
    )
    Box(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.widthIn(max = 480.dp)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    // The lens floats above page content. Rim touches belong to the rail.
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                },
        ) {
            Box(
                Modifier.matchParentSize()
                    .shadow(6.dp, railShape, clip = false)
                    .clip(railShape)
                    .border(1.dp, railEdge, railShape),
            ) {
                railBackdrop(Modifier.matchParentSize())
                Box(Modifier.matchParentSize().background(railTint))
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 3.dp)) {
                GlassLensPlacement(Modifier.matchParentSize(), center, width, movement) {
                    Box(Modifier.clip(railShape)) {
                        lensBackdrop(Modifier.matchParentSize().graphicsLayer { alpha = movement() })
                        Box(Modifier.matchParentSize().lensSurface(dark, colors.primaryContainer, movement))
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .selectableGroup()
                        .glassLensContent(
                            center = { if (rtl) 1f - center() else center() },
                            width = width,
                            intensity = movement,
                        ),
                ) {
                    labels.forEachIndexed { index, label ->
                        val tint by animateColorAsState(
                            if (index == selected) selectedTint else colors.onSurfaceVariant,
                            animationSpec = tween(180),
                            label = "Tab foreground",
                        )
                        Column(
                            Modifier.weight(1f)
                                .fillMaxHeight()
                                .heightIn(min = 48.dp)
                                .testTag("nav_$index")
                                .clip(tabShape)
                                .selectable(
                                    selected = index == selected,
                                    interactionSource = interactions[index],
                                    indication = ripple(color = colors.primary),
                                    role = Role.Tab,
                                    onClick = { onTabSelected(index) },
                                )
                                .padding(horizontal = 3.dp, vertical = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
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
                GlassLensPlacement(Modifier.matchParentSize(), center, width, movement) {
                    Box(Modifier.lensRim(dark, movement))
                }
            }
        }
    }
}

@Composable
private fun GlassLensPlacement(
    modifier: Modifier,
    center: () -> Float,
    width: () -> Float,
    movement: () -> Float,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val lensWidth = (width() * constraints.maxWidth).roundToInt().coerceIn(0, constraints.maxWidth)
        val lensHeight = (constraints.maxHeight - 2.dp.toPx() * (1f - movement())).roundToInt().coerceAtLeast(0)
        val lens = measurables.single().measure(Constraints.fixed(lensWidth, lensHeight))
        val left = (center() * constraints.maxWidth - lensWidth * 0.5f).roundToInt()
        layout(constraints.maxWidth, constraints.maxHeight) {
            lens.placeRelative(left, (constraints.maxHeight - lensHeight) / 2)
        }
    }
}

private fun Modifier.lensSurface(dark: Boolean, primaryContainer: Color, movement: () -> Float) = drawWithCache {
    val idle = Brush.verticalGradient(
        listOf(
            if (dark) Color(0xFF112B21) else Color(0xFFEDF8EE),
            if (dark) Color(0xFF061911) else primaryContainer,
        ),
    )
    val sheen = Brush.verticalGradient(
        0.00f to Color.White.copy(alpha = if (dark) 0.27f else 0.55f),
        0.22f to Color.White.copy(alpha = 0.07f),
        0.50f to Color.Transparent,
        0.80f to Color.Transparent,
        1.00f to Color(0xFFACDDE0).copy(alpha = if (dark) 0.27f else 0.33f),
    )
    onDrawBehind {
        val strength = movement()
        drawRect(idle, alpha = (1f - 1.45f * strength).coerceAtLeast(0f))
        drawRect(sheen, alpha = strength)
    }
}

private fun Modifier.lensRim(dark: Boolean, movement: () -> Float) = drawWithCache {
    val white = Color.White
    val cyan = Color(0xFF84ECF4)
    val violet = Color(0xFF9B91E7)
    val amber = Color(0xFFECCC93)
    val strokeWidth = 1.2.dp.toPx()
    val inset = strokeWidth / 2
    val rim = Brush.sweepGradient(
        0.00f to white.copy(alpha = 0.25f),
        0.16f to violet.copy(alpha = 0.80f),
        0.25f to white.copy(alpha = 0.70f),
        0.39f to cyan.copy(alpha = 0.76f),
        0.50f to white.copy(alpha = 0.22f),
        0.65f to violet.copy(alpha = 0.76f),
        0.76f to white.copy(alpha = if (dark) 0.92f else 0.98f),
        0.89f to amber.copy(alpha = 0.64f),
        1.00f to white.copy(alpha = 0.25f),
        center = Offset(size.width / 2, size.height / 2),
    )
    val glint = Path().apply {
        moveTo(size.width * 0.14f, size.height * 0.18f)
        cubicTo(
            size.width * 0.27f, size.height * 0.025f,
            size.width * 0.68f, size.height * 0.025f,
            size.width * 0.85f, size.height * 0.17f,
        )
    }
    val reflected = Path().apply {
        moveTo(size.width * 0.17f, size.height * 0.85f)
        cubicTo(
            size.width * 0.37f, size.height * 0.98f,
            size.width * 0.74f, size.height * 0.99f,
            size.width * 0.87f, size.height * 0.82f,
        )
    }
    val topLight = Brush.horizontalGradient(
        0.10f to Color.Transparent,
        0.26f to violet.copy(alpha = 0.76f),
        0.52f to white.copy(alpha = 0.88f),
        0.72f to cyan.copy(alpha = 0.64f),
        0.90f to Color.Transparent,
    )
    val bottomLight = Brush.horizontalGradient(
        0.10f to Color.Transparent,
        0.30f to cyan.copy(alpha = 0.70f),
        0.52f to white.copy(alpha = 0.64f),
        0.77f to violet.copy(alpha = 0.72f),
        0.92f to Color.Transparent,
    )
    onDrawBehind {
        val strength = movement()
        drawRoundRect(
            brush = rim,
            topLeft = Offset(inset, inset),
            size = Size((size.width - strokeWidth).coerceAtLeast(0f), (size.height - strokeWidth).coerceAtLeast(0f)),
            cornerRadius = CornerRadius((size.minDimension / 2 - inset).coerceAtLeast(0f)),
            style = Stroke(strokeWidth),
            alpha = strength,
        )
        drawPath(glint, topLight, alpha = strength, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round))
        drawPath(reflected, bottomLight, alpha = strength, style = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round))
    }
}

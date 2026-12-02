package io.github.byshadow64.tgproxy.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun GlassTabBar(
    labels: List<String>,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    onTabDropped: (Int) -> Unit,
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
    val animation = rememberCoroutineScope()
    var settleJob by remember { mutableStateOf<Job?>(null) }
    var held by remember { mutableStateOf(false) }
    var dragPosition by remember { mutableStateOf<Float?>(null) }
    val lensPressure = animateFloatAsState(
        targetValue = if (held) 1f else 0f,
        animationSpec = tween(if (held) 110 else 240, easing = FastOutSlowInEasing),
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
        (dragPosition ?: pagePosition?.invoke() ?: animatedPosition?.value ?: selected.toFloat())
            .coerceIn(0f, labels.lastIndex.toFloat())
    }
    val movement = {
        val page = position()
        sin((page - floor(page)) * PI).toFloat().coerceIn(0f, 1f)
    }
    val lift = { maxOf(movement(), lensPressure.value) }
    val center = { (position() + 0.5f) / labels.size }
    val width = {
        val x = center()
        val expanded = (0.98f + 0.22f * lift()) / labels.size
        expanded.coerceAtMost(2f * minOf(x, 1f - x))
    }
    val currentPosition by rememberUpdatedState(position)
    val currentWidth by rememberUpdatedState(width)
    val currentTab by rememberUpdatedState(selected)
    val dropTab by rememberUpdatedState(onTabDropped)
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
            Box(Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 3.dp)
                .testTag("glass_tab_track")
                .pointerInput(labels.size, rtl) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val trackWidth = size.width.toFloat()
                        if (trackWidth <= 0f) return@awaitEachGesture
                        val start = currentPosition()
                        val logicalX = if (rtl) trackWidth - down.position.x else down.position.x
                        val lensCenter = (start + 0.5f) / labels.size
                        if (abs(logicalX / trackWidth - lensCenter) > currentWidth() * 0.5f) return@awaitEachGesture

                        val pendingSettle = settleJob?.isActive == true
                        settleJob?.cancel()
                        held = true
                        var dragging = false
                        var destination: Int? = null
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (pointer.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                                val delta = pointer.position - down.position
                                val shift = (if (rtl) -delta.x else delta.x) * labels.size / trackWidth
                                val preview = (start + shift).coerceIn(0f, labels.lastIndex.toFloat())
                                if (!pointer.pressed) {
                                    if (dragging) {
                                        pointer.consume()
                                        dragPosition = preview
                                        destination = preview.roundToInt()
                                    }
                                    break
                                }
                                if (!dragging && abs(delta.y) > viewConfiguration.touchSlop &&
                                    abs(delta.y) >= abs(delta.x)) break
                                if (dragging || abs(delta.x) > viewConfiguration.touchSlop) {
                                    dragging = true
                                    dragPosition = preview
                                    pointer.consume()
                                }
                            }
                        } finally {
                            held = false
                            val preview = dragPosition
                            if ((dragging || pendingSettle) && preview != null) {
                                val target = destination ?: currentTab
                                if (destination != null && target != currentTab) dropTab(target)
                                settleJob = animation.launch {
                                    Animatable(preview).animateTo(
                                        target.toFloat(), tween(210, easing = FastOutSlowInEasing),
                                    ) { dragPosition = value }
                                    dragPosition = null
                                }
                            }
                        }
                    }
                },
            ) {
                GlassLensPlacement(Modifier.matchParentSize(), center, width, lift) {
                    Box(Modifier.clip(railShape)) {
                        lensBackdrop(Modifier.matchParentSize().graphicsLayer { alpha = lift() })
                        Box(Modifier.matchParentSize().lensSurface(dark, colors.primaryContainer, lift))
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .selectableGroup()
                        .glassLensContent(
                            center = { if (rtl) 1f - center() else center() },
                            width = width,
                            intensity = lift,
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
                                    interactionSource = null,
                                    indication = ripple(color = colors.primary),
                                    role = Role.Tab,
                                    onClick = {
                                        settleJob?.cancel()
                                        dragPosition = null
                                        onTabSelected(index)
                                    },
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
                GlassLensPlacement(Modifier.matchParentSize(), center, width, lift) {
                    Box(Modifier.lensRim(dark, lift))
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
        0.00f to Color.White.copy(alpha = if (dark) 0.38f else 0.61f),
        0.10f to Color.White.copy(alpha = if (dark) 0.15f else 0.30f),
        0.29f to Color.White.copy(alpha = 0.035f),
        0.54f to Color.Transparent,
        0.81f to Color.Black.copy(alpha = if (dark) 0.14f else 0.06f),
        0.94f to Color(0xFF95B8AE).copy(alpha = if (dark) 0.10f else 0.18f),
        1.00f to Color(0xFFB7E2D7).copy(alpha = if (dark) 0.36f else 0.46f),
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
    val mint = Color(0xFF8EE6C5)
    val amber = Color(0xFFECCC93)
    val strokeWidth = 1.05.dp.toPx()
    val inset = strokeWidth / 2
    val edgeSize = Size((size.width - strokeWidth).coerceAtLeast(0f), (size.height - strokeWidth).coerceAtLeast(0f))
    val edgeRadius = CornerRadius(edgeSize.minDimension / 2)
    val rim = Brush.sweepGradient(
        0.00f to white.copy(alpha = 0.30f),
        0.16f to violet.copy(alpha = 0.79f),
        0.23f to cyan.copy(alpha = 0.83f),
        0.27f to white.copy(alpha = 0.68f),
        0.36f to mint.copy(alpha = 0.64f),
        0.50f to white.copy(alpha = 0.18f),
        0.64f to violet.copy(alpha = 0.79f),
        0.70f to cyan.copy(alpha = 0.88f),
        0.76f to white.copy(alpha = if (dark) 0.96f else 0.99f),
        0.85f to mint.copy(alpha = 0.74f),
        0.90f to amber.copy(alpha = 0.51f),
        1.00f to white.copy(alpha = 0.30f),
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
        0.24f to violet.copy(alpha = 0.51f),
        0.39f to cyan.copy(alpha = 0.72f),
        0.54f to white.copy(alpha = 0.93f),
        0.73f to mint.copy(alpha = 0.58f),
        0.90f to Color.Transparent,
    )
    val fringe = Brush.horizontalGradient(
        0.16f to Color.Transparent,
        0.34f to Color(0xFFF3B5A4).copy(alpha = 0.34f),
        0.61f to cyan.copy(alpha = 0.26f),
        0.85f to Color.Transparent,
    )
    val bottomLight = Brush.horizontalGradient(
        0.10f to Color.Transparent,
        0.30f to cyan.copy(alpha = 0.70f),
        0.52f to white.copy(alpha = 0.64f),
        0.77f to violet.copy(alpha = 0.72f),
        0.92f to Color.Transparent,
    )
    val bevel = Brush.verticalGradient(
        0f to white.copy(alpha = if (dark) 0.30f else 0.49f),
        0.27f to Color.Transparent,
        0.65f to Color.Black.copy(alpha = if (dark) 0.31f else 0.16f),
        1f to Color.Black.copy(alpha = if (dark) 0.48f else 0.22f),
    )
    onDrawBehind {
        val strength = movement()
        if (strength <= 0f) return@onDrawBehind
        drawRoundRect(
            brush = bevel,
            topLeft = Offset(inset, inset),
            size = edgeSize,
            cornerRadius = edgeRadius,
            style = Stroke(2.4.dp.toPx()),
            alpha = strength,
        )
        drawRoundRect(
            brush = rim,
            topLeft = Offset(inset, inset),
            size = edgeSize,
            cornerRadius = edgeRadius,
            style = Stroke(strokeWidth),
            alpha = strength,
        )
        drawPath(glint, topLight, alpha = strength * 0.27f, style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round))
        translate(top = 0.95.dp.toPx()) {
            drawPath(glint, fringe, alpha = strength, style = Stroke(0.65.dp.toPx(), cap = StrokeCap.Round))
        }
        drawPath(glint, topLight, alpha = strength, style = Stroke(0.9.dp.toPx(), cap = StrokeCap.Round))
        drawPath(reflected, bottomLight, alpha = strength, style = Stroke(1.15.dp.toPx(), cap = StrokeCap.Round))
    }
}

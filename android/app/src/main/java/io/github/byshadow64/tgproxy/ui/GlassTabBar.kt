package io.github.byshadow64.tgproxy.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.input.pointer.util.VelocityTracker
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

private data class LensTravel(
    val page: Float,
    val trailingPage: Float = page,
    val speed: Float = 0f,
    val followingTouch: Boolean = false,
    val destination: Int? = null,
    val direction: Float = 0f,
)

private data class LensGeometry(val center: Float, val width: Float, val height: Float, val energy: Float)

@Composable
internal fun GlassTabBar(
    labels: List<String>,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    onTabDropped: (Int) -> Unit,
    lensBackdrop: @Composable (Modifier) -> Unit = {},
    railBackdrop: @Composable (Modifier) -> Unit = {},
    pagePosition: (() -> Float)? = null,
    isPageScrolling: (() -> Boolean)? = null,
    pageDragging: Boolean = false,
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
    var travel by remember { mutableStateOf<LensTravel?>(null) }
    val lensPressure = animateFloatAsState(
        targetValue = if (held) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.79f, stiffness = if (held) 640f else 330f),
        label = "Tab lens pressure",
    )
    val animatedPosition = if (pagePosition == null) {
        animateFloatAsState(
            targetValue = selected.toFloat(),
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 320f),
            label = "Tab lens slide",
        )
    } else null
    val frame = {
        travel ?: LensTravel(pagePosition?.invoke() ?: animatedPosition?.value ?: selected.toFloat())
    }
    val geometry = {
        val pose = frame()
        val page = pose.page
        val press = lensPressure.value.coerceIn(0f, 1f)
        val moving = if (travel == null) {
            sin((page - floor(page)) * PI).toFloat().coerceIn(0f, 1f)
        } else {
            (abs(pose.speed) / 8f).coerceIn(0f, 1f)
        }
        val stretch = if (pose.followingTouch) maxOf(moving, 0.34f) else moving
        val energy = maxOf(stretch, press * 0.63f)
        val proximity = pose.destination?.let { 1f - (abs(it - pose.page) / 0.58f).coerceIn(0f, 1f) } ?: 0f
        val landing = proximity * proximity * (3f - 2f * proximity)
        val lag = (page - pose.trailingPage).coerceIn(-0.56f, 0.56f)
        val extension = (lag * pose.direction * 0.55f).coerceIn(-0.11f, 0.29f)
        val pageStretch = if (travel == null) 0.13f * moving else extension
        val touchStretch = if (pose.followingTouch) 0.07f * press else 0f
        val width = ((1.045f + pageStretch + touchStretch - 0.23f * landing * moving
            - 0.048f * press) / labels.size).coerceAtMost(1f)
        LensGeometry(
            center = ((page + 0.5f - lag * 0.28f) / labels.size).coerceIn(width / 2f, 1f - width / 2f),
            width = width,
            height = 0.97f - 0.12f * stretch + 0.02f * press,
            energy = energy,
        )
    }
    val pageScrolling by rememberUpdatedState(isPageScrolling)
    val settleLens: (Int, LensTravel) -> Unit = { target, from ->
        settleJob?.cancel()
        // Own the lens transition. The pager can skip intermediate pages on a long jump.
        val direction = (target - from.page).compareTo(0f).toFloat()
        var pose = from.copy(followingTouch = false, destination = target, direction = direction)
        travel = pose
        settleJob = animation.launch {
            coroutineScope {
                launch {
                    Animatable(from.page).animateTo(
                        target.toFloat(),
                        spring(dampingRatio = 0.87f, stiffness = 265f, visibilityThreshold = 0.003f),
                        initialVelocity = from.speed.coerceIn(-8f, 8f),
                    ) {
                        pose = pose.copy(page = value, speed = velocity)
                        travel = pose
                    }
                }
                Animatable(from.trailingPage).animateTo(
                    target.toFloat(),
                    spring(dampingRatio = 0.70f, stiffness = 153f, visibilityThreshold = 0.003f),
                ) {
                    pose = pose.copy(trailingPage = value)
                    travel = pose
                }
            }
            snapshotFlow { pageScrolling?.invoke() == true }.first { !it }
            travel = null
        }
    }
    LaunchedEffect(pageDragging) {
        if (pageDragging && !held) {
            settleJob?.cancel()
            travel = null
        }
    }
    val currentFrame by rememberUpdatedState(frame)
    val currentGeometry by rememberUpdatedState(geometry)
    val settle by rememberUpdatedState(settleLens)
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
                        val start = currentFrame().page.coerceIn(0f, labels.lastIndex.toFloat())
                        val logicalX = if (rtl) trackWidth - down.position.x else down.position.x
                        val lens = currentGeometry()
                        if (abs(logicalX / trackWidth - lens.center) > lens.width * 0.5f) return@awaitEachGesture

                        val pendingSettle = settleJob?.isActive == true
                        settleJob?.cancel()
                        held = true
                        var dragging = false
                        var destination: Int? = null
                        val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (pointer.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                                val delta = pointer.position - down.position
                                val tabsPerPixel = (if (rtl) -1f else 1f) * labels.size / trackWidth
                                val shift = delta.x * tabsPerPixel
                                val preview = (start + shift).coerceIn(0f, labels.lastIndex.toFloat())
                                velocity.addPosition(pointer.uptimeMillis, pointer.position)
                                if (!pointer.pressed) {
                                    if (dragging) {
                                        pointer.consume()
                                        val speed = velocity.calculateVelocity().x * tabsPerPixel
                                        travel = travel?.copy(page = preview, speed = speed)
                                        destination = preview.roundToInt()
                                    }
                                    break
                                }
                                if (!dragging && abs(delta.y) > viewConfiguration.touchSlop &&
                                    abs(delta.y) >= abs(delta.x)) break
                                if (dragging || abs(delta.x) > viewConfiguration.touchSlop) {
                                    dragging = true
                                    val speed = velocity.calculateVelocity().x * tabsPerPixel
                                    val lag = (speed / 14f).coerceIn(-0.46f, 0.46f)
                                    travel = LensTravel(preview, preview - lag, speed, followingTouch = true,
                                        direction = speed.compareTo(0f).toFloat())
                                    pointer.consume()
                                }
                            }
                        } finally {
                            held = false
                            val preview = travel
                            if ((dragging || pendingSettle) && preview != null) {
                                val target = destination ?: currentTab
                                if (destination != null && target != currentTab) dropTab(target)
                                // Cancelled drags return directly instead of carrying the fling forward.
                                settle(target, if (destination == null) preview.copy(speed = 0f) else preview)
                            }
                        }
                    }
                },
            ) {
                GlassLensPlacement(Modifier.matchParentSize(), geometry) {
                    Box(Modifier.clip(railShape)) {
                        lensBackdrop(Modifier.matchParentSize().graphicsLayer { alpha = 0.83f + 0.16f * geometry().energy })
                        Box(Modifier.matchParentSize().lensSurface(dark) { geometry().energy })
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .selectableGroup()
                        .glassLensContent(
                            center = { geometry().center.let { if (rtl) 1f - it else it } },
                            width = { geometry().width },
                            height = { geometry().height },
                            intensity = { geometry().energy },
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
                                        settleLens(index, frame())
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
                GlassLensPlacement(Modifier.matchParentSize(), geometry) {
                    Box(Modifier.testTag("glass_tab_lens").lensRim(dark) { geometry().energy })
                }
            }
        }
    }
}

@Composable
private fun GlassLensPlacement(
    modifier: Modifier,
    geometry: () -> LensGeometry,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val shape = geometry()
        val lensWidth = (shape.width * constraints.maxWidth).roundToInt()
        val lensHeight = (shape.height * constraints.maxHeight).roundToInt()
        val lens = measurables.single().measure(Constraints.fixed(lensWidth, lensHeight))
        val left = (shape.center * constraints.maxWidth - lensWidth * 0.5f).roundToInt()
        layout(constraints.maxWidth, constraints.maxHeight) {
            lens.placeRelative(left, (constraints.maxHeight - lensHeight) / 2)
        }
    }
}

private fun Modifier.lensSurface(dark: Boolean, energy: () -> Float) = drawWithCache {
    val tint = if (dark) Color(0xFF121C20) else Color(0xFFEAF2F3)
    val sheen = Brush.verticalGradient(
        0.00f to Color(0xFF121820).copy(alpha = if (dark) 0.42f else 0.22f),
        0.17f to Color.White.copy(alpha = if (dark) 0.09f else 0.23f),
        0.34f to Color.Transparent,
        0.68f to Color.Transparent,
        0.88f to Color(0xFF202C33).copy(alpha = if (dark) 0.14f else 0.09f),
        1.00f to Color(0xFF0D151D).copy(alpha = if (dark) 0.32f else 0.19f),
    )
    onDrawBehind {
        val motion = energy()
        drawRect(tint, alpha = (if (dark) 0.101f else 0.15f) - 0.043f * motion)
        drawRect(sheen, alpha = 0.73f + 0.27f * motion)
    }
}

private fun Modifier.lensRim(dark: Boolean, energy: () -> Float) = drawWithCache {
    val white = Color.White
    val cyan = Color(0xFF84ECF4)
    val violet = Color(0xFF9B91E7)
    val mint = Color(0xFF8EE6C5)
    val amber = Color(0xFFECCC93)
    val strokeWidth = 0.70.dp.toPx()
    val inset = strokeWidth / 2
    val edgeSize = Size((size.width - strokeWidth).coerceAtLeast(0f), (size.height - strokeWidth).coerceAtLeast(0f))
    val edgeRadius = CornerRadius(edgeSize.minDimension / 2)
    val rim = Brush.sweepGradient(
        0.00f to white.copy(alpha = 0.19f),
        0.12f to violet.copy(alpha = 0.45f),
        0.21f to cyan.copy(alpha = 0.85f),
        0.26f to mint.copy(alpha = 0.50f),
        0.38f to white.copy(alpha = 0.24f),
        0.50f to white.copy(alpha = 0.17f),
        0.61f to amber.copy(alpha = 0.37f),
        0.68f to violet.copy(alpha = 0.66f),
        0.74f to cyan.copy(alpha = 0.78f),
        0.80f to white.copy(alpha = if (dark) 0.92f else 0.99f),
        0.88f to mint.copy(alpha = 0.50f),
        1.00f to white.copy(alpha = 0.19f),
        center = Offset(size.width / 2, size.height / 2),
    )
    val glint = Path().apply {
        moveTo(size.width * 0.13f, size.height * 0.24f)
        cubicTo(
            size.width * 0.24f, size.height * 0.047f,
            size.width * 0.72f, size.height * 0.035f,
            size.width * 0.86f, size.height * 0.23f,
        )
    }
    val reflected = Path().apply {
        moveTo(size.width * 0.16f, size.height * 0.78f)
        cubicTo(
            size.width * 0.28f, size.height * 0.96f,
            size.width * 0.74f, size.height * 0.955f,
            size.width * 0.87f, size.height * 0.77f,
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
    val warmFringe = Brush.horizontalGradient(
        0.10f to Color.Transparent,
        0.24f to Color(0xFFE8A2C0).copy(alpha = 0.66f),
        0.36f to amber.copy(alpha = 0.54f),
        0.56f to Color.Transparent,
    )
    val coolFringe = Brush.horizontalGradient(
        0.36f to Color.Transparent,
        0.57f to mint.copy(alpha = 0.54f),
        0.73f to cyan.copy(alpha = 0.71f),
        0.90f to Color.Transparent,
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
    val innerShadow = Brush.horizontalGradient(
        0.09f to Color.Transparent,
        0.27f to Color(0xFF070B12).copy(alpha = if (dark) 0.71f else 0.37f),
        0.54f to Color(0xFF060813).copy(alpha = if (dark) 0.82f else 0.43f),
        0.73f to Color(0xFF070B12).copy(alpha = if (dark) 0.70f else 0.32f),
        0.91f to Color.Transparent,
    )
    onDrawBehind {
        val motion = energy()
        val strength = 0.50f + 0.50f * motion
        val fringeStrength = 0.64f + 0.36f * motion
        drawRoundRect(
            brush = bevel,
            topLeft = Offset(inset, inset),
            size = edgeSize,
            cornerRadius = edgeRadius,
            style = Stroke(1.85.dp.toPx()),
            alpha = strength * 0.73f,
        )
        drawRoundRect(
            brush = rim,
            topLeft = Offset(inset, inset),
            size = edgeSize,
            cornerRadius = edgeRadius,
            style = Stroke(strokeWidth),
            alpha = strength * 0.76f,
        )
        val lip = Stroke(3.2.dp.toPx(), cap = StrokeCap.Round)
        val colorLine = Stroke(0.85.dp.toPx(), cap = StrokeCap.Round)
        translate(top = 1.2.dp.toPx()) {
            drawPath(glint, innerShadow, alpha = 0.77f + 0.19f * motion, style = lip)
            drawPath(glint, warmFringe, alpha = fringeStrength, style = colorLine)
        }
        translate(top = -1.1.dp.toPx()) {
            drawPath(reflected, innerShadow, alpha = 0.67f + 0.26f * motion, style = lip)
            drawPath(reflected, coolFringe, alpha = fringeStrength, style = colorLine)
        }
        drawPath(glint, topLight, alpha = strength, style = Stroke(0.85.dp.toPx(), cap = StrokeCap.Round))
        drawPath(reflected, bottomLight, alpha = strength, style = Stroke(1.05.dp.toPx(), cap = StrokeCap.Round))
    }
}

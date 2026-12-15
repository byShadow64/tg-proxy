package io.github.byshadow64.tgproxy.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FloatSpringSpec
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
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
import io.github.byshadow64.tgproxy.ui.theme.LightGlass
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

private data class LensTravel(val page: Float, val speed: Float = 0f, val stretch: Float = 0f) {
    fun step(position: Float, velocity: Float, target: Float, stiffness: Float, damping: Float): LensTravel {
        val resistance = 2f * damping * sqrt(stiffness) * abs(velocity)
        val restoringForce = stiffness * (target - position) * velocity.compareTo(0f)
        val speedFraction = (abs(velocity) / 10f).coerceIn(0f, 1f)
        // Acceleration pulls the glass along its travel. Braking reverses that strain.
        val strain = 0.19f * speedFraction -
            0.27f * ((resistance - restoringForce) / 160f).coerceIn(0f, speedFraction)
        return LensTravel(position, velocity, stretch + 0.38f * (strain - stretch))
    }
}

private data class LensGeometry(val center: Float, val width: Float, val height: Float, val lift: Float)

@Composable
internal fun GlassTabBar(
    labels: List<String>,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    onTabDropped: (Int) -> Unit,
    lensBackdrop: @Composable (Modifier, () -> Float) -> Unit = { _, _ -> },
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
    var travelJob by remember { mutableStateOf<Job?>(null) }
    var followJob by remember { mutableStateOf<Job?>(null) }
    var dragTarget by remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    var raised by remember { mutableStateOf(false) }
    var pageGestureRaised by remember { mutableStateOf(false) }
    var travel by remember { mutableStateOf<LensTravel?>(null) }
    val lensRaised = raised || pageGestureRaised
    val lift = animateFloatAsState(
        targetValue = if (lensRaised) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = if (lensRaised) 510f else 340f),
        label = "Tab lens lift",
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
        val heightLift = lift.value.coerceIn(0f, 1f)
        val width = ((1f / labels.size + 0.046f * heightLift) * (1f + pose.stretch * heightLift))
            .coerceAtMost(1f)
        // The soft overhang lets the raised glass clear the ends of the dock.
        val visibleInset = (width / 2f - 0.052f * heightLift).coerceAtLeast(0f)
        LensGeometry(
            center = ((pose.page + 0.5f) / labels.size).coerceIn(visibleInset, 1f - visibleInset),
            width = width,
            height = (0.90f + 0.26f * heightLift) / (1f + 0.54f * pose.stretch * heightLift),
            lift = heightLift,
        )
    }
    val pageScrolling by rememberUpdatedState(isPageScrolling)
    val moveLens: (Float, Boolean) -> Unit = { target, finish ->
        val from = frame()
        travelJob?.cancel()
        followJob?.cancel()
        raised = true
        travel = from
        travelJob = animation.launch {
            val stiffness = 285f
            val damping = 0.78f
            var pose = from
            Animatable(from.page).animateTo(
                target,
                spring(dampingRatio = damping, stiffness = stiffness, visibilityThreshold = 0.006f),
                initialVelocity = from.speed.coerceIn(-18f, 18f),
            ) {
                pose = pose.step(value, velocity, target, stiffness, damping)
                travel = pose
            }
            travel = LensTravel(target)
            if (finish) {
                // Quick taps still show the full lift. Keep control of the pose until the pager catches up.
                snapshotFlow { lift.value >= 0.96f && pageScrolling?.invoke() != true }.first { it }
                raised = false
                snapshotFlow { lift.value <= 0.02f }.first { it }
                travel = null
            }
        }
    }
    val followFinger: (Float) -> Unit = { target ->
        dragTarget = target
        if (followJob?.isActive != true) {
            val from = frame()
            travelJob?.cancel()
            followJob = animation.launch {
                val stiffness = 930f
                val damping = 0.88f
                val solver = FloatSpringSpec(damping, stiffness, 0.003f)
                val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
                var pose = from
                var lastFrame = withFrameNanos { it }
                // Keep one spring alive across pointer events so each frame carries position and velocity forward.
                while (scale > 0f && (abs(pose.page - dragTarget) > 0.004f || abs(pose.speed) > 0.04f)) {
                    val now = withFrameNanos { it }
                    val elapsed = ((now - lastFrame).coerceAtMost(50_000_000L) / scale).toLong()
                    val next = dragTarget
                    val position = solver.getValueFromNanos(elapsed, pose.page, next, pose.speed)
                    val velocity = solver.getVelocityFromNanos(elapsed, pose.page, next, pose.speed)
                    pose = pose.step(position, velocity, next, stiffness, damping)
                    travel = pose
                    lastFrame = now
                }
                travel = LensTravel(dragTarget)
            }
        }
    }
    LaunchedEffect(pageDragging) {
        if (pageDragging) {
            pageGestureRaised = true
            if (!held) {
                travelJob?.cancel()
                followJob?.cancel()
                raised = false
                travel = null
            }
        } else if (pageGestureRaised) {
            // Keep the glass raised across the finger-up frame and the pager's settle.
            withFrameNanos { }
            snapshotFlow { lift.value >= 0.96f && pageScrolling?.invoke() != true }.first { it }
            pageGestureRaised = false
        }
    }
    val move by rememberUpdatedState(moveLens)
    val follow by rememberUpdatedState(followFinger)
    val currentTab by rememberUpdatedState(selected)
    val selectTab by rememberUpdatedState(onTabSelected)
    val dropTab by rememberUpdatedState(onTabDropped)
    val selectedTint = if (dark) Color.White else colors.onPrimaryContainer

    val railTint = Brush.verticalGradient(
        listOf(
            if (dark) Color(0xFF145C47).copy(alpha = 0.85f) else LightGlass.railTop,
            if (dark) Color(0xFF00271F).copy(alpha = 0.83f) else LightGlass.railBottom,
        ),
    )
    val railEdge = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.66f else 0.98f),
            colors.outline.copy(alpha = if (dark) 0.39f else 0.41f),
            if (dark) colors.primary.copy(alpha = 0.68f) else colors.outline.copy(alpha = 0.50f),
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
                        val tabsPerPixel = labels.size / trackWidth
                        fun pageAt(x: Float): Float = (if (rtl) trackWidth - x else x) * tabsPerPixel - 0.5f
                        val pressedTab = floor(pageAt(down.position.x) + 0.5f).toInt().coerceIn(labels.indices)
                        held = true
                        move(pressedTab.toFloat(), false)
                        var dragging = false
                        var destination: Int? = null
                        val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (pointer.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                                val delta = pointer.position - down.position
                                val finger = pageAt(pointer.position.x)
                                velocity.addPosition(pointer.uptimeMillis, pointer.position)
                                if (!pointer.pressed) {
                                    val speed = velocity.calculateVelocity().x * tabsPerPixel * (if (rtl) -1 else 1)
                                    val projection = (speed * 0.085f).coerceIn(-0.88f, 0.88f)
                                    destination = if (dragging) (finger + projection).roundToInt().coerceIn(labels.indices)
                                        else pressedTab
                                    pointer.consume()
                                    break
                                }
                                if (!dragging && abs(delta.y) > viewConfiguration.touchSlop &&
                                    abs(delta.y) >= abs(delta.x)) break
                                if (dragging || abs(delta.x) > viewConfiguration.touchSlop) {
                                    dragging = true
                                    val end = finger.coerceIn(0f, labels.lastIndex.toFloat())
                                    val beyond = finger - end
                                    follow(end + beyond / (1f + abs(beyond) * 5f))
                                    pointer.consume()
                                }
                            }
                        } finally {
                            held = false
                            val target = destination ?: currentTab
                            move(target.toFloat(), true)
                            if (destination != null && (target != currentTab || pageScrolling?.invoke() == true)) {
                                if (dragging) dropTab(target) else selectTab(target)
                            }
                        }
                    }
                },
            ) {
                GlassLensPlacement(Modifier.matchParentSize(), geometry) {
                    Box(Modifier.clip(railShape)) {
                        val platter = if (dark) Color(0xFF006341) else LightGlass.lens
                        Box(Modifier.matchParentSize().drawBehind {
                            drawRect(platter, alpha = 0.98f * (1f - geometry().lift))
                        })
                        // Keep dark labels legible even as the lens crosses a dark button or graphic.
                        lensBackdrop(Modifier.matchParentSize().graphicsLayer {
                            alpha = geometry().lift * if (dark) 1f else LightGlass.LENS_BACKDROP_ALPHA
                        }) { geometry().lift }
                        Box(Modifier.matchParentSize().lensSheen(dark) { geometry().lift })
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
                            lift = { geometry().lift },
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
                                        moveLens(index.toFloat(), true)
                                        if (index != selected || isPageScrolling?.invoke() == true) onTabSelected(index)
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
                    Box(Modifier.testTag("glass_tab_lens").lensRim(dark, colors.primary) { geometry().lift })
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

private fun Modifier.lensSheen(dark: Boolean, lift: () -> Float) = drawWithCache {
    val sheen = Brush.verticalGradient(
        0f to Color.White.copy(alpha = if (dark) 0.19f else 0.36f),
        0.26f to Color.White.copy(alpha = if (dark) 0.045f else 0.09f),
        0.55f to Color.Transparent,
        1f to Color.White.copy(alpha = if (dark) 0.09f else 0.13f),
    )
    val flash = if (dark) Color(0xFF6DFFBB) else Color.White
    val flare = listOf(flash.copy(alpha = 0.87f), flash.copy(alpha = 0f))
    val r = size.height.coerceAtLeast(1f)
    val upper = Brush.radialGradient(flare, Offset(size.width * 0.24f, -0.07f * r), radius = r * 0.54f)
    val lower = Brush.radialGradient(flare, Offset(size.width * 0.76f, 1.08f * r), radius = r * 0.43f)
    // Keep the bright lower reflection on the rim, clear of the tab label at any font scale.
    val rimScale = (10.dp.toPx() / r).coerceAtMost(1f)
    onDrawBehind {
        val raised = lift()
        drawRect(sheen)
        drawRect(upper, alpha = 1f - raised)
        scale(1f, rimScale, pivot = Offset(0f, r)) {
            drawRect(lower, alpha = 1f - raised)
        }
    }
}

private fun Modifier.lensRim(dark: Boolean, accent: Color, lift: () -> Float) = drawWithCache {
    val width = 0.9.dp.toPx()
    val inset = width / 2f
    val inner = Size((size.width - width).coerceAtLeast(0f), (size.height - width).coerceAtLeast(0f))
    val edge = Brush.verticalGradient(
        0f to Color.White.copy(alpha = if (dark) 0.56f else 0.78f),
        0.34f to if (dark) Color.White.copy(alpha = 0.15f) else accent.copy(alpha = 0.32f),
        0.66f to if (dark) Color.White.copy(alpha = 0.07f) else accent.copy(alpha = 0.42f),
        1f to if (dark) Color(0xFFBDFFDC).copy(alpha = 0.88f) else accent.copy(alpha = 0.62f),
    )
    val stroke = Stroke(width)
    onDrawBehind {
        drawRoundRect(edge, Offset(inset, inset), inner, CornerRadius(inner.minDimension / 2f),
            style = stroke, alpha = 0.85f + lift() * 0.15f)
    }
}

package io.github.byshadow64.tgproxy.ui

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal class GlassBackdrop(val layer: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Unspecified)
}

@Composable
internal fun rememberGlassBackdrop(): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdrop(layer) }
}

/** Record only the page behind the tabs. The rail and lens must not enter this layer. */
internal fun Modifier.recordGlassBackdrop(backdrop: GlassBackdrop): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return this
    return onGloballyPositioned { backdrop.origin = it.positionInRoot() }
        .drawWithContent {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                backdrop.layer.record { this@drawWithContent.drawContent() }
                drawLayer(backdrop.layer)
            } else {
                drawContent()
            }
        }
}

/**
 * Replay the same display list into this small surface in root coordinates.
 * The caller clips the outer shape. The tab foreground has its own lens.
 */
@Composable
internal fun GlassBackdropSample(
    backdrop: GlassBackdrop,
    modifier: Modifier,
    refract: Boolean,
    lift: () -> Float = { 1f },
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    var origin by remember { mutableStateOf(Offset.Unspecified) }
    val density = LocalDensity.current
    val radius = with(density) { (if (refract) 2.dp else 6.dp).toPx() }
    val blur = remember(radius) { BlurEffect(radius, radius, TileMode.Clamp) }
    val softFocus = with(density) { 0.29.dp.toPx() }
    val dispersion = with(density) { 2.45.dp.toPx() }
    val lens = if (refract && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        remember(softFocus, dispersion) { runCatching { RefractionLens(softFocus, dispersion) }.getOrNull() }
    } else null

    Box(modifier
        .onGloballyPositioned { origin = it.positionInRoot() }
        .graphicsLayer {
            renderEffect = if (refract && lift() <= 0.02f) null
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lens?.effect(size) ?: blur
            } else blur
        }
        .drawBehind {
            if (refract && lift() <= 0.02f) return@drawBehind
            val source = backdrop.origin
            val destination = origin
            if (source.isSpecified && destination.isSpecified && backdrop.layer.size != IntSize.Zero &&
                drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                val offset = source - destination
                clipRect {
                    translate(offset.x, offset.y) { drawLayer(backdrop.layer) }
                }
            }
        })
}

/** Refract the visible labels and icons without changing the layout or hit targets. */
@Composable
internal fun Modifier.glassLensContent(
    center: () -> Float,
    width: () -> Float,
    height: () -> Float,
    lift: () -> Float,
): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    val dispersion = with(LocalDensity.current) { 1.62.dp.toPx() }
    val lens = remember(dispersion) { runCatching { TabForegroundLens(dispersion) }.getOrNull() } ?: return this
    return graphicsLayer {
        val strength = lift().coerceIn(0f, 1f)
        renderEffect = if (strength > 0.02f) lens.effect(size, center(), width(), height(), strength) else null
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class TabForegroundLens(dispersion: Float) {
    private val shader = RuntimeShader(TAB_FOREGROUND_SHADER).apply {
        setFloatUniform("dispersion", dispersion)
    }
    private var lastSize = Size.Zero
    private var lastCenter = 0f
    private var lastWidth = 0f
    private var lastHeight = 0f
    private var lastStrength = 0f
    private var effect: RenderEffect? = null

    fun effect(size: Size, center: Float, width: Float, height: Float, strength: Float): RenderEffect? {
        if (!size.isSpecified || size.width <= 1f || size.height <= 1f ||
            !center.isFinite() || width <= 0f || height <= 0f) return null
        if (lastSize == size && lastCenter == center && lastWidth == width &&
            lastHeight == height && lastStrength == strength) return effect
        lastSize = size
        lastCenter = center
        lastWidth = width
        lastHeight = height
        lastStrength = strength
        effect = runCatching {
            shader.setFloatUniform("stageSize", size.width, size.height)
            shader.setFloatUniform("lensCenter", center * size.width)
            shader.setFloatUniform("lensWidth", width * size.width)
            shader.setFloatUniform("lensHeight", height * size.height)
            shader.setFloatUniform("strength", strength)
            AndroidRenderEffect.createRuntimeShaderEffect(shader, "foreground").asComposeRenderEffect()
        }.getOrNull()
        return effect
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class RefractionLens(softFocus: Float, dispersion: Float) {
    private val shader = RuntimeShader(REFRACTION_SHADER).apply {
        setFloatUniform("dispersion", dispersion)
    }
    private val focus = AndroidRenderEffect.createBlurEffect(softFocus, softFocus, Shader.TileMode.CLAMP)
    private var lastSize = Size.Zero
    private var effect: RenderEffect? = null

    fun effect(size: Size): RenderEffect? {
        if (!size.isSpecified || size.width <= 1f || size.height <= 1f) return null
        if (lastSize != size) {
            lastSize = size
            effect = runCatching {
                shader.setFloatUniform("lensSize", size.width, size.height)
                val refraction = AndroidRenderEffect.createRuntimeShaderEffect(shader, "background")
                AndroidRenderEffect.createChainEffect(refraction, focus).asComposeRenderEffect()
            }.getOrNull()
        }
        return effect
    }
}

// The bevel bends samples along the outward normal. The flat center and the
// outermost rim meet the input layer without displacement.
private const val CONVEX_OPTICS = """
    float2 capsuleProfile(float2 point, float2 halfSize, float radius) {
        float2 spine = max(halfSize - float2(radius), float2(0.0));
        return point - clamp(point, -spine, spine);
    }

    float2 opticalOffset(float2 profile, float depth, float strength) {
        float bevel = smoothstep(0.49, 0.80, depth) * (1.0 - smoothstep(0.84, 1.0, depth));
        return profile * (0.25 * bevel * strength);
    }

    float2 spectralOffset(float2 profile, float radius, float depth, float limit) {
        float band = smoothstep(0.56, 0.85, depth) * (1.0 - smoothstep(0.93, 1.0, depth));
        float2 normal = profile / max(1.0, length(profile));
        float2 tangent = float2(-normal.y, normal.x);
        // A sideways component separates the colors across edges in the sampled text.
        return (0.50 * normal + 0.86 * tangent) * (min(limit, radius * 0.14) * band);
    }

    half4 spectralMix(half4 red, half4 center, half4 blue, half amount) {
        half alpha = mix(center.a, max(center.a, max(red.a, blue.a)), amount);
        half3 shifted = min(half3(red.r, center.g, blue.b), half3(alpha));
        return half4(mix(center.rgb, shifted, amount), alpha);
    }

    float2 bounded(float2 point, float2 bounds) {
        return clamp(point, float2(0.5), bounds - float2(0.5));
    }
"""

private const val REFRACTION_SHADER = """
    uniform shader background;
    uniform float2 lensSize;
    uniform float dispersion;
""" + CONVEX_OPTICS + """
    half4 main(float2 point) {
        float2 halfSize = lensSize * 0.5;
        float radius = max(1.0, min(halfSize.x, halfSize.y));
        float2 delta = point - halfSize;
        float2 profile = capsuleProfile(delta, halfSize, radius);
        float depth = length(profile) / radius;
        float2 bent = point + opticalOffset(profile, depth, 1.0);
        half4 green = background.eval(bounded(bent, lensSize));
        float2 spread = spectralOffset(profile, radius, depth, dispersion);
        if (dot(spread, spread) < 0.04) return green;
        half4 red = background.eval(bounded(bent + spread, lensSize));
        half4 blue = background.eval(bounded(bent - spread, lensSize));
        return spectralMix(red, green, blue, half(0.65));
    }
"""

private const val TAB_FOREGROUND_SHADER = """
    uniform shader foreground;
    uniform float2 stageSize;
    uniform float lensCenter;
    uniform float lensWidth;
    uniform float lensHeight;
    uniform float strength;
    uniform float dispersion;
""" + CONVEX_OPTICS + """
    half4 main(float2 point) {
        float2 halfSize = float2(lensWidth, lensHeight) * 0.5;
        float2 delta = point - float2(lensCenter, stageSize.y * 0.5);
        float radius = max(1.0, min(halfSize.x, halfSize.y));
        float2 profile = capsuleProfile(delta, halfSize, radius);
        float depth = length(profile) / radius;
        if (depth >= 1.0) return foreground.eval(point);
        float core = 1.0 - smoothstep(0.36, 0.89, depth);
        float2 bent = point + opticalOffset(profile, depth, strength * 0.61)
            - delta * (0.07 * strength * core);
        half4 green = foreground.eval(bounded(bent, stageSize));
        float2 spread = spectralOffset(profile, radius, depth, dispersion) * strength;
        if (dot(spread, spread) < 0.04) return green;
        half4 red = foreground.eval(bounded(bent + spread, stageSize));
        half4 blue = foreground.eval(bounded(bent - spread, stageSize));
        return spectralMix(red, green, blue, half(0.39 * strength));
    }
"""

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
internal fun GlassBackdropSample(backdrop: GlassBackdrop, modifier: Modifier, refract: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    var origin by remember { mutableStateOf(Offset.Unspecified) }
    val radius = with(LocalDensity.current) { (if (refract) 2.dp else 6.dp).toPx() }
    val blur = remember(radius) { BlurEffect(radius, radius, TileMode.Clamp) }
    val softFocus = with(LocalDensity.current) { 0.8.dp.toPx() }
    val lens = if (refract && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        remember(softFocus) { runCatching { RefractionLens(softFocus) }.getOrNull() }
    } else null

    Box(modifier
        .onGloballyPositioned { origin = it.positionInRoot() }
        .graphicsLayer {
            renderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lens?.effect(size) ?: blur
            } else blur
        }
        .drawBehind {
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
    intensity: () -> Float,
): Modifier {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
    val lens = remember { runCatching { TabForegroundLens() }.getOrNull() } ?: return this
    return graphicsLayer {
        val strength = intensity().coerceIn(0f, 1f)
        renderEffect = if (strength > 0.015f) lens.effect(size, center(), width(), strength) else null
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class TabForegroundLens {
    private val shader = RuntimeShader(TAB_FOREGROUND_SHADER)

    fun effect(size: Size, center: Float, width: Float, strength: Float): RenderEffect? {
        if (!size.isSpecified || size.width <= 1f || size.height <= 1f || width <= 0f) return null
        return runCatching {
            shader.setFloatUniform("stageSize", size.width, size.height)
            shader.setFloatUniform("lensCenter", center * size.width)
            shader.setFloatUniform("lensWidth", width * size.width)
            shader.setFloatUniform("strength", strength)
            AndroidRenderEffect.createRuntimeShaderEffect(shader, "foreground").asComposeRenderEffect()
        }.getOrNull()
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class RefractionLens(softFocus: Float) {
    private val shader = RuntimeShader(REFRACTION_SHADER)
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

// The rounded profile bends the image more near the curved glass rim. Inward
// sampling stays inside the small render surface, including during lens motion.
private const val REFRACTION_SHADER = """
    uniform shader background;
    uniform float2 lensSize;

    half4 main(float2 point) {
        float2 center = lensSize * 0.5;
        float radius = max(min(center.x, center.y), 1.0);
        float2 straight = max(center - float2(radius), float2(0.0));
        float2 delta = point - center;
        float2 crossSection = delta - clamp(delta, -straight, straight);
        float rim = smoothstep(0.48, 1.0, length(crossSection) / radius);
        float2 displacement = delta * (0.13 + 0.24 * rim) + crossSection * (0.05 + 0.10 * rim);
        float2 samplePoint = clamp(point - displacement, float2(0.5), lensSize - float2(0.5));
        return background.eval(samplePoint);
    }
"""

private const val TAB_FOREGROUND_SHADER = """
    uniform shader foreground;
    uniform float2 stageSize;
    uniform float lensCenter;
    uniform float lensWidth;
    uniform float strength;

    half4 main(float2 point) {
        float2 halfSize = float2(lensWidth * 0.5, stageSize.y * 0.5);
        float2 d = point - float2(lensCenter, halfSize.y);
        float radius = max(1.0, min(halfSize.x, halfSize.y));
        float2 spine = max(halfSize - float2(radius), float2(0.0));
        float2 profile = d - clamp(d, -spine, spine);
        float depth = length(profile) / radius;
        half4 original = foreground.eval(point);
        if (depth >= 1.0) return original;

        float shoulder = smoothstep(0.37, 0.92, depth);
        float edge = 1.0 - smoothstep(0.95, 1.0, depth);
        float2 bent = point + strength * (profile * (0.85 * shoulder - 0.19) - d * 0.13);
        float2 spread = profile * (0.038 * shoulder * strength);
        half4 red = foreground.eval(bent + spread);
        half4 green = foreground.eval(bent);
        half4 blue = foreground.eval(bent - spread);
        half4 refracted = half4(red.r, green.g, blue.b, max(red.a, max(green.a, blue.a)));
        return mix(original, refracted, half(edge * strength));
    }
"""

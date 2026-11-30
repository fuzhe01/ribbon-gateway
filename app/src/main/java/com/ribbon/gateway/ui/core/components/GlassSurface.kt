package com.ribbon.gateway.ui.core.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/**
 * G1 暗透折射液态玻璃材质。
 *
 * 背景：通过 [backdrop] 采样下层壁纸（独立 GraphicsLayer，由 LocalGlassBackdrop 提供）。
 * 着色：整体保留 [brightness] 比例的亮度；边缘 [edgeW] 内按圆角矩形 SDF 内距向外折射，
 * 位移 = t² × [refract]，t = 1 − 内距/edgeW，方向为卡片中心指向像素；
 * 最外 [ringW] 叠加菲涅尔亮环 [ringA]。无模糊、无白色描边。
 *
 * API 33+ 走 AGSL 真折射；26–32 或无背景层时降级为半透明深色填充 + 极细内发光边。
 *
 * @param backdrop 壁纸背景层；null 走降级
 * @param shape 裁剪形状
 * @param radius 圆角半径，与 shape 一致
 * @param brightness 保留亮度比例（0.78 即压暗 22%），降级填充 alpha = 1 − brightness
 */
@Composable
internal fun GlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    radius: Dp,
    modifier: Modifier = Modifier,
    brightness: Float = 0.78f,
    edgeW: Dp = 11.dp,
    refract: Dp = 19.dp,
    ringW: Dp = 0.7.dp,
    ringA: Float = 0.55f,
    content: @Composable () -> Unit = {},
) {
    if (backdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val density = LocalDensity.current
        val radiusPx = with(density) { radius.toPx() }
        val edgePx = with(density) { edgeW.toPx() }
        val refractPx = with(density) { refract.toPx() }
        val ringPx = with(density) { ringW.toPx() }
        Box(
            modifier.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    val w = size.width
                    val h = size.height
                    // 首帧尺寸未知时跳过着色器，避免 NaN uniform 崩溃
                    if (w.isFinite() && h.isFinite() && w > 0f && h > 0f) {
                        // 向外采样需要边界外的壁纸像素：扩大记录区，坐标用 offset 补偿
                        padding = maxOf(padding, refractPx)
                        val off = -padding
                        val rPx = radiusPx.coerceAtMost(w.coerceAtMost(h) / 2f)
                        val ePx = edgePx.coerceAtMost(w / 2f)
                        val fPx = refractPx.coerceAtMost(w / 2f)
                        val gPx = ringPx.coerceAtLeast(1f)
                        // 着色器编译失败不能拖垮 App，失败时退回普通玻璃
                        runCatching {
                            runtimeShaderEffect("g1", G1_AGSL, "content") {
                                setFloatUniform("resolution", w, h)
                                setFloatUniform("offset", off, off)
                                setFloatUniform("radius", rPx)
                                setFloatUniform("edgeW", ePx)
                                setFloatUniform("refract", fPx)
                                setFloatUniform("ringW", gPx)
                                setFloatUniform("brightness", brightness)
                                setFloatUniform("ringA", ringA)
                            }
                        }
                    }
                },
                highlight = { Highlight(alpha = 0f) },
                shadow = { Shadow(alpha = 0f) },
                innerShadow = { InnerShadow(alpha = 0f) },
                onDrawSurface = { drawRect(Color.Transparent) },
            ),
        ) { content() }
    } else {
        // 降级：低不透明度压暗层，壁纸直接透出；1dp 低透明度内发光边
        val fill = Color(0f, 0f, 0f, (1f - brightness).coerceIn(0f, 1f))
        val glow = com.ribbon.gateway.ui.core.WbTheme.colors.cardGloss
        Box(
            modifier
                .clip(shape)
                .background(fill)
                .innerGlow(shape, glow),
        ) { content() }
    }
}

/** 极细内发光边：贴边 1dp 低透明度亮色，模拟玻璃边缘微弱反光。 */
private fun Modifier.innerGlow(shape: Shape, color: Color): Modifier =
    drawWithCache {
        val stroke = 1.dp.toPx()
        val outline = shape.createOutline(size, layoutDirection, this)
        onDrawWithContent {
            drawContent()
            drawOutline(outline, color, style = Stroke(width = stroke))
        }
    }

/** G1 着色器：圆角矩形 SDF 内距 → t² 边缘折射 + 整体保留亮度 + 菲涅尔亮环。 */
private const val G1_AGSL = """
uniform shader content;
uniform float2 resolution;
uniform float2 offset;
uniform float radius;
uniform float edgeW;
uniform float refract;
uniform float ringW;
uniform float brightness;
uniform float ringA;

float sdRoundRect(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - (halfSize - float2(r, r));
    float2 q0 = max(q, float2(0.0, 0.0));
    return length(q0) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 coord) {
    float2 halfSize = resolution * 0.5;
    float2 p = (coord + offset) - halfSize;
    float dist = -sdRoundRect(p, halfSize, radius);
    float t = max(0.0, 1.0 - dist / edgeW);
    float push = t * t * refract;
    float2 n = p / max(length(p), 0.0001);
    half4 c = content.eval(coord + n * push);
    float3 rgb = c.rgb * brightness;
    float k = max(0.0, 1.0 - dist / ringW) * ringA;
    rgb = rgb + (float3(1.0, 1.0, 1.0) - rgb) * k;
    return half4(rgb, 1.0);
}
"""

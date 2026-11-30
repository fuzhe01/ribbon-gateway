package com.ribbon.gateway.ui.core.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/**
 * G1 暗透折射液态玻璃材质。
 *
 * 背景：通过 [backdrop] 采样下层壁纸（独立 GraphicsLayer，由 LocalGlassBackdrop 提供）。
 * 着色：整体保留 [brightness] 比例的亮度；采用 vibrancy、轻微 blur 与 lens 形成边缘折射。
 * 外侧阴影与内侧阴影形成卡片厚度，不使用白色描边。
 *
 * API 33+ 走 AGSL 真折射；26–32 或无背景层时降级为半透明深色填充 + 极细内发光边。
 *
 * @param backdrop 壁纸背景层；null 走降级
 * @param shape 裁剪形状
 * @param radius 圆角半径，与 shape 一致
 * @param brightness 保留亮度比例（0.55 即压暗 45%），降级填充 alpha = 1 − brightness
 */
@Composable
internal fun GlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    radius: Dp,
    modifier: Modifier = Modifier,
    brightness: Float = 0.55f,
    edgeW: Dp = 11.dp,
    refract: Dp = 19.dp,
    ringW: Dp = 0.7.dp,
    ringA: Float = 0f,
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
                        // 采用底部导航指示器同款：vibrancy + 轻微 blur + lens，取消白色描边
                        vibrancy()
                        blur(8.dp.toPx() * 1.35f)
                        runCatching { lens(refractPx * 0.67f, refractPx * 0.5f) }
                    }
                },
                highlight = { Highlight(alpha = 0f) },
                shadow = { Shadow(radius = 8.dp.toPx(), alpha = 0.35f) },
                innerShadow = { InnerShadow(radius = 3.dp.toPx(), alpha = 0.18f) },
                onDrawSurface = {
                    drawRect(Color(0f, 0f, 0f, (1f - brightness).coerceIn(0f, 1f)))
                },
                // 表面覆盖一层很淡的玻璃光泽，让文字有夹在玻璃层之间的层次
                onDrawFront = {
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color(1f, 1f, 1f, 0.06f),
                            0.42f to Color(1f, 1f, 1f, 0.01f),
                            1f to Color(0f, 0f, 0f, 0.10f),
                        )
                    )
                },
            )
                .border(
                    width = 0.4.dp,
                    color = Color(1f, 1f, 1f, 0.10f),
                    shape = shape,
                ),
        ) { content() }
    } else {
        // 降级：低不透明度压暗层，壁纸直接透出，不描边
        val fill = Color(0f, 0f, 0f, (1f - brightness).coerceIn(0f, 1f))
        Box(
            modifier
                .clip(shape)
                .background(fill),
        ) { content() }
    }
}

/** 底部导航指示器同款玻璃效果。 */

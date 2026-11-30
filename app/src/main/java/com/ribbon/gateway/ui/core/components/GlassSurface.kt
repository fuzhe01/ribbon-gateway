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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.ribbon.gateway.ui.core.WbTheme

/**
 * G1 液态玻璃材质。
 *
 * 背景：通过 [backdrop] 采样下层内容（页面级 GraphicsLayer，由 LocalGlassBackdrop 提供）。
 * 效果：lens 折射（库自带，底部导航栏同款）+ vibrancy 透亮 + 整体压暗 [darken]。
 * 无模糊、无白色描边。
 *
 * API 33+ 真折射；26–32 或无背景层时降级为半透明深色填充 + 极细内发光边。
 *
 * @param backdrop 页面背景层；null 走降级
 * @param shape 裁剪形状（需为 RoundedRectangle，lens 按它提取角半径）
 * @param refract 折射高度（边缘吸光带宽度的一半）
 */
@Composable
internal fun GlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    radius: Dp,
    modifier: Modifier = Modifier,
    darken: Float = 0.78f,
    refract: Dp = 10.dp,
    content: @Composable () -> Unit = {},
) {
    if (backdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        shape is com.kyant.shapes.RoundedRectangle
    ) {
        Box(
            modifier.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    runCatching { lens(refract.toPx(), refract.toPx() * 1.7f) }
                },
                highlight = { Highlight(alpha = 0f) },
                shadow = { Shadow(alpha = 0f) },
                innerShadow = { InnerShadow(alpha = 0f) },
                onDrawSurface = {
                    drawRect(Color(0f, 0f, 0f, (1f - darken)))
                },
            ),
        ) { content() }
    } else {
        // 降级：压暗等效的半透明深色 + 1dp 低透明度内发光边
        val fill = if (WbTheme.colors.isDark) Color(0xC70F1419) else Color(0xB31B222B)
        val glow = Color.White.copy(alpha = 0.07f)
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

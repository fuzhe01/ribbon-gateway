package com.ribbon.gateway.ui.screen.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbDimensDefault
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.ribbon.gateway.ui.core.WbTheme

// StSpace 的尺寸常量转发到 WbDimensDefault（WbTheme 的默认尺寸源），一份权威、改 WbTheme 自动带动这里。
// 前提：项目无 LocalWbDimens 覆盖点（现查 WbTheme:373 `LocalWbDimens provides WbDimensDefault` 是唯一注入）。
// 用 WbDimensDefault（顶层 val、非 Composable）而非 WbTheme.dimens（@Composable getter），
// 因为本对象有非 Composable 用法（如 StGlassPanel 的 shape 默认参数），转发到 @Composable 会编译失败。
// ⚠️ 若将来引入主题覆盖（有人给 LocalWbDimens provides 别的值），这里必须同步改造，否则两套令牌会分家。
internal object StSpace {
    val none: Dp get() = WbDimensDefault.none
    val xxs: Dp get() = WbDimensDefault.xxs
    val xs: Dp get() = WbDimensDefault.xs
    val sm: Dp get() = WbDimensDefault.sm
    val md: Dp get() = WbDimensDefault.md
    val lg: Dp get() = WbDimensDefault.lg
    val xl: Dp get() = WbDimensDefault.xl

    val pageTop: Dp get() = WbDimensDefault.pageTopSpace
    val bottomInset = 100.dp

    val touchMin: Dp get() = WbDimensDefault.touchMin
    val rowHeight: Dp get() = WbDimensDefault.touchRow
    val buttonHeight: Dp get() = WbDimensDefault.touchButton
    val fieldMin: Dp get() = WbDimensDefault.touchMin

    val cardRadius: Dp get() = WbDimensDefault.radiusCard
    val dialogRadius: Dp get() = WbDimensDefault.radiusCard
    val inputRadius: Dp get() = WbDimensDefault.radiusInput
    val pillRadius: Dp get() = WbDimensDefault.radiusPill
    val cardInner = 14.dp
    val hairline: Dp get() = WbDimensDefault.hairline
    val ringStroke = 1.5.dp
    // radioDot 与 WbDimensDefault.cardGap 碰巧同值(10)，但语义无关：圆点直径 vs 卡片间距，不转发。
    val radioDot = 10.dp
    // sheetSlide 与 WbDimensDefault.touchButton 碰巧同值(48)，但语义无关：底部面板滑动距离 vs 按钮高，不转发。
    val sheetSlide = 48.dp

    const val DIALOG_MAX_HEIGHT_RATIO = 0.55f
    const val DIALOG_WIDTH_RATIO = 0.90f

    const val BLUR_RADIUS_DP = 24f
    const val RIM_WIDTH_DP = 0.8f
    const val WINDOW_BLUR_DP = 26f
}

internal object StColor {
    val onAccent = Color(0xFFFFFFFF)
    val scrim = Color(0x9E000000)
}

internal object StMotion {
    const val ENTER_MS = 240
    const val EXIT_MS = 120
    const val ENTER_SCALE = 0.95f
    const val EXIT_SCALE = 0.97f
}

internal object StGlass {
    val lightPanel = Color(0xF2F7FAFC)
    val darkPanel = Color(0xE61A1C1F)
    val lightRim = Color(0x8CFFFFFF)
    val darkRim = Color(0x2EFFFFFF)
    val lightSpecular = Color(0x66FFFFFF)
    val darkSpecular = Color(0x1FFFFFFF)
    val lightField = Color(0x66FFFFFF)
    val darkField = Color(0x14FFFFFF)

    @Composable
    fun panel(): Color = if (WbTheme.colors.isDark) darkPanel else lightPanel

    @Composable
    fun rim(): Color = if (WbTheme.colors.isDark) darkRim else lightRim

    @Composable
    fun field(): Color = if (WbTheme.colors.isDark) darkField else lightField
}

@Composable
internal fun StGlassPanel(
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(StSpace.dialogRadius),
    content: @Composable ColumnScope.() -> Unit,
) {
    val dark = WbTheme.colors.isDark
    val panelColor = StGlass.panel()
    val rimColor = StGlass.rim()
    val specularColor = if (dark) StGlass.darkSpecular else StGlass.lightSpecular

    val bd = backdrop
    val surface: Modifier = if (bd != null) {
        Modifier.drawBackdrop(
            backdrop = bd,
            shape = { shape },
            effects = {
                vibrancy()
                blur(StSpace.BLUR_RADIUS_DP.dp.toPx())
            },
            highlight = { Highlight(alpha = if (dark) 0.9f else 0.45f) },
            shadow = { Shadow() },
            onDrawSurface = { drawRect(panelColor) },
        )
    } else {
        Modifier
            .clip(shape)
            .background(panelColor)
    }

    Column(
        modifier
            .then(surface)
            .clip(shape)
            .drawWithContent {
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to specularColor,
                        0.35f to Color.Transparent,
                        endY = size.height * 0.35f,
                    ),
                )
                drawContent()
            }
            .border(StSpace.RIM_WIDTH_DP.dp, rimColor, shape)
            .padding(horizontal = StSpace.xl, vertical = StSpace.xl),
        content = content,
    )
}

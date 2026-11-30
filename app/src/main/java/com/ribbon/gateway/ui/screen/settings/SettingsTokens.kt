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

// 设置页尺寸转发到统一主题令牌。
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
}

internal object StGlass {
    @Composable
    fun field(): Color = WbTheme.colors.surfaceHigh
}

package com.ribbon.gateway.ui.core

import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.RoundedRectangle

/**
 * 形状工具。
 *
 * continuous 曲率（Apple 的连续圆角）不是标准 RoundedCornerShape 能画的 ——
 * 后者是四段圆弧拼接，拐角处有可见的「硬」过渡。
 * [com.kyant.shapes] 的 RoundedRectangle 实现了真正的连续曲率，
 * 由 `libs/shapes-1.2.1.jar` 提供（旧项目同样用 jar，无 Maven 坐标）。
 */
object WbShapes {

    /** continuous 曲率圆角。 */
    fun continuous(radius: Dp): Shape =
        RoundedRectangle(radius, RoundedCornerStyle.Continuous)

    /** 胶囊形（两端全圆）。 */
    fun pill(): Shape =
        com.kyant.shapes.Capsule(RoundedCornerStyle.Continuous)
}

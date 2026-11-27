package com.ribbon.gateway.ui.core

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp

object WbShapes {

    // 旧项目用 com.kyant.shapes（continuous 曲率圆角），该库不在依赖里。
    // 先用标准 RoundedCornerShape 顶上；要恢复 continuous 曲率需引入 kyant shapes 依赖。
    fun continuous(radius: Dp): Shape = RoundedCornerShape(radius)

    fun pill(): Shape = CircleShape
}

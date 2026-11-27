package com.ribbon.gateway.ui.core

import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.RoundedRectangle

object WbShapes {

    fun continuous(radius: Dp): Shape =
        RoundedRectangle(radius, RoundedCornerStyle.Continuous)

    fun pill(): Shape =
        com.kyant.shapes.Capsule(RoundedCornerStyle.Continuous)
}

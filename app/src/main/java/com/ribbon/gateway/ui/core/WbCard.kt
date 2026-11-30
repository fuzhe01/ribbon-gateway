package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme

enum class WbCardMaterial {
    Solid,

    Frosted,

    Translucent,
}

@Composable
fun WbCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    material: WbCardMaterial = WbCardMaterial.Translucent,
    contentPadding: Dp = WbTheme.dimens.cardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val shape = WbShapes.continuous(WbTheme.radius.card)
    // Translucent 走 G1 液态玻璃：采样壁纸层做边缘折射，无背景层时组件内降级
    if (material == WbCardMaterial.Translucent) {
        GlassSurface(
            backdrop = com.ribbon.gateway.ui.core.LocalGlassBackdrop.current,
            shape = shape,
            radius = WbTheme.radius.card,
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                    .padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(dimens.xs),
                content = content,
            )
        }
        return
    }
    val fill = when (material) {
        WbCardMaterial.Solid -> colors.card
        WbCardMaterial.Frosted -> colors.cardAlt
        WbCardMaterial.Translucent -> colors.cardTranslucent
    }

    val base = modifier
        .fillMaxWidth()
        .clip(shape)
        .background(fill)
        .border(dimens.hairline, colors.cardBorder, shape)
    val clickable = if (onClick != null) base.clickable(onClick = onClick) else base

    Column(
        modifier = clickable.padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(dimens.xs),
        content = content,
    )
}

@Composable
fun WbGroupTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    val dimens = WbTheme.dimens
    Text(
        text = text,
        style = WbTheme.type.label,
        color = WbTheme.colors.textSecondary,
        modifier = modifier.padding(top = dimens.xl, bottom = dimens.sm),
    )
}

@Composable
fun WbRowDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = WbTheme.dimens.cardPadding,
) {
    val dimens = WbTheme.dimens
    Row(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .padding(start = startInset)
                .fillMaxWidth()
                .height(dimens.hairline)
                .background(WbTheme.colors.divider),
        )
    }
}

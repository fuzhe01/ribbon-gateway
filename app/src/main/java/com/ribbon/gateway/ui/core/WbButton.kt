package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme

enum class WbButtonStyle {
    Primary,

    Secondary,

    Danger,
}

@Composable
fun WbButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    style: WbButtonStyle = WbButtonStyle.Primary,
    fillWidth: Boolean = false,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val shape = WbShapes.continuous(WbTheme.radius.button)

    val background: Color = when (style) {
        WbButtonStyle.Danger -> colors.badSolid.copy(alpha = if (enabled) 1f else DisabledAlpha)
        WbButtonStyle.Primary -> colors.accentSolid.copy(alpha = if (enabled) 1f else DisabledAlpha)
        WbButtonStyle.Secondary -> Color.Transparent
    }
    val contentColor: Color = when (style) {
        WbButtonStyle.Danger, WbButtonStyle.Primary -> colors.onAccent
        WbButtonStyle.Secondary -> if (enabled) colors.accent else colors.textTertiary
    }
    val borderColor: Color = when (style) {
        WbButtonStyle.Secondary -> if (enabled) colors.accentBorder else colors.divider
        else -> Color.Transparent
    }

    val widthModifier = if (fillWidth) Modifier else Modifier.wrapContentWidth()
    Box(
        modifier = modifier
            .then(widthModifier)
            .alpha(if (enabled) 1f else DisabledAlphaSecondary)
            .defaultMinSize(minHeight = dimens.touchButton)
            .clip(shape)
            .background(background)
            .border(dimens.hairline, borderColor, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = dimens.lg, vertical = dimens.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = WbTheme.type.label,
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Deprecated("改用 style = WbButtonStyle.Primary / Secondary / Danger", level = DeprecationLevel.WARNING)
@Composable
fun WbButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = true,
    danger: Boolean = false,
    fillWidth: Boolean = false,
) {
    WbButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        style = when {
            danger -> WbButtonStyle.Danger
            primary -> WbButtonStyle.Primary
            else -> WbButtonStyle.Secondary
        },
        fillWidth = fillWidth,
    )
}

private const val DisabledAlpha = 0.4f

private const val DisabledAlphaSecondary = 0.34f

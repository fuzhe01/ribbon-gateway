package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import com.ribbon.gateway.ui.core.WbTheme

@Composable
fun WbEmpty(
    modifier: Modifier = Modifier,
    title: String = "",
    hint: String? = null,
    text: String? = null,
    icon: ImageVector = Icons.Filled.Info,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val heading = title.ifEmpty { text.orEmpty() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = dimens.pageMargin, vertical = dimens.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.textTertiary,
            modifier = Modifier.size(dimens.iconNav),
        )
        Spacer(Modifier.height(dimens.md))
        Text(
            text = heading,
            style = WbTheme.type.body,
            color = colors.textSecondary,
            textAlign = TextAlign.Center,
        )
        if (!hint.isNullOrEmpty()) {
            Spacer(Modifier.height(dimens.xs))
            Text(
                text = hint,
                style = WbTheme.type.caption,
                color = colors.textTertiary,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (!actionText.isNullOrEmpty() && onAction != null) {
            Spacer(Modifier.height(dimens.md))
            WbButton(text = actionText, onClick = onAction, style = WbButtonStyle.Secondary)
        }
    }
}

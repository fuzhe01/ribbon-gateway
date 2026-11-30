package com.ribbon.gateway.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import com.ribbon.gateway.ui.core.WbTheme

@Composable
fun RibbonTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    WbTheme(darkTheme = dark, content = content)
}

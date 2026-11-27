package com.ribbon.gateway.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6EA8FE),
    onPrimary = Color(0xFF0A2540),
    primaryContainer = Color(0xFF1A3A5C),
    onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = Color(0xFF7FDBCA),
    onSecondary = Color(0xFF0B2B26),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFF0F4F8),
    surface = Color(0xFF141A22),
    onSurface = Color(0xFFF0F4F8),
    surfaceVariant = Color(0xFF1E2732),
    onSurfaceVariant = Color(0xFFC8D4DF),
    outline = Color(0xFF3A4652),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2D0000),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E4FF),
    onPrimaryContainer = Color(0xFF0A2540),
    secondary = Color(0xFF0D9488),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF131A20),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF131A20),
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF4A5863),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF),
)

@Composable
fun RibbonTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        content = content,
    )
}

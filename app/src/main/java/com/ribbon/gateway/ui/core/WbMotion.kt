package com.ribbon.gateway.ui.core

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role

@Composable
fun Modifier.wbJellyPress(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) 0.965f else 1f,
        animationSpec = if (WbTheme.reduceMotion) snap() else spring(
            dampingRatio = 0.62f,
            stiffness = 620f,
        ),
        label = "wbJellyPress",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

fun Modifier.wbJellyClickable(
    enabled: Boolean = true,
    role: Role? = Role.Button,
    onClick: () -> Unit,
): Modifier = composed {
    val interactionSource = remember { MutableInteractionSource() }
    wbJellyPress(interactionSource, enabled).clickable(
        enabled = enabled,
        role = role,
        interactionSource = interactionSource,
        indication = null,
        onClick = onClick,
    )
}

@Composable
fun wbDialogEnter(): EnterTransition = if (WbTheme.reduceMotion) {
    fadeIn(animationSpec = snap())
} else {
    fadeIn(animationSpec = tween(150)) + scaleIn(
        initialScale = 0.94f,
        animationSpec = spring(dampingRatio = 0.76f, stiffness = 520f),
    )
}

@Composable
fun wbDialogExit(): ExitTransition = if (WbTheme.reduceMotion) {
    fadeOut(animationSpec = snap())
} else {
    fadeOut(animationSpec = tween(120)) + scaleOut(
        targetScale = 0.97f,
        animationSpec = tween(120),
    )
}

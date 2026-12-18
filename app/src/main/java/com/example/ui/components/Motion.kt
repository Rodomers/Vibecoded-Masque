package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Staggered entrance animation (subtle fade + upward glide) for screen sections and cards.
 * Keeps total reveal crisp and under ~300ms per item.
 */
@Composable
fun StaggeredReveal(
    index: Int,
    modifier: Modifier = Modifier,
    staggerDelayMs: Long = 35L,
    content: @Composable () -> Unit
) {
    val alphaAnim = remember { Animatable(0f) }
    val offsetYPx = with(LocalDensity.current) { 14.dp.toPx() }
    val translateAnim = remember { Animatable(offsetYPx) }

    LaunchedEffect(Unit) {
        delay((index.coerceAtMost(8)) * staggerDelayMs)
        alphaAnim.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
        )
    }
    LaunchedEffect(Unit) {
        delay((index.coerceAtMost(8)) * staggerDelayMs)
        translateAnim.animateTo(
            targetValue = 0f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            )
        )
    }

    Box(
        modifier = modifier.graphicsLayer {
            alpha = alphaAnim.value
            translationY = translateAnim.value
        }
    ) {
        content()
    }
}

/**
 * Applies a subtle spring press-scale bounce driven by an existing [MutableInteractionSource].
 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.97f
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "press_scale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Directional horizontal slide + fade transition for top-level tab navigation.
 */
fun directionalTabTransition(forward: Boolean): ContentTransform {
    val slideIn = slideInHorizontally(
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing)
    ) { width -> if (forward) width / 12 else -width / 12 } + fadeIn(
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
    )
    val slideOut = slideOutHorizontally(
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
    ) { width -> if (forward) -width / 16 else width / 16 } + fadeOut(
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)
    )
    return slideIn togetherWith slideOut
}

/**
 * Vertical micro-transition for animated status labels and numeric metrics.
 */
@Composable
fun <T> AnimatedStatusText(
    targetState: T,
    modifier: Modifier = Modifier,
    label: String = "status_text",
    content: @Composable (T) -> Unit
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = {
            (slideInVertically(tween(200, easing = FastOutSlowInEasing)) { it / 3 } +
                fadeIn(tween(200))) togetherWith
                (slideOutVertically(tween(150, easing = FastOutSlowInEasing)) { -it / 3 } +
                    fadeOut(tween(150)))
        },
        label = label
    ) { state ->
        content(state)
    }
}

/**
 * Subtle icon swap animation (scale + fade) for theme toggle, status indicators, and checkmarks.
 */
@Composable
fun <T> AnimatedIconSwap(
    targetState: T,
    modifier: Modifier = Modifier,
    label: String = "icon_swap",
    content: @Composable (T) -> Unit
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = {
            (scaleIn(initialScale = 0.72f, animationSpec = spring(stiffness = Spring.StiffnessMedium)) +
                fadeIn(tween(180))) togetherWith
                (scaleOut(targetScale = 0.72f, animationSpec = tween(140)) +
                    fadeOut(tween(140)))
        },
        label = label
    ) { state ->
        content(state)
    }
}

/**
 * Smooth vertical expand/collapse wrapper for banners, logs, and conditional panels.
 */
@Composable
fun SmoothExpandVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            )
        ) + fadeIn(tween(200)),
        exit = shrinkVertically(
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium
            )
        ) + fadeOut(tween(150))
    ) {
        content()
    }
}

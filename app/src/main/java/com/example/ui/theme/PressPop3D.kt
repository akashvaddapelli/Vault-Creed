package com.example.ui.theme

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal data class PressPop3DVisualSnapshot(
    val progress: Float,
    val scaleX: Float,
    val scaleY: Float,
    val translationY: Float,
    val shadowElevation: Float,
    val rotationX: Float,
    val rotationY: Float
)

internal val LocalPressPop3DReduceMotionOverride = compositionLocalOf<Boolean?> { null }
internal val LocalPressPop3DSnapshotObserver = compositionLocalOf<((PressPop3DVisualSnapshot) -> Unit)?> { null }

internal fun isReduceMotionOrNoAnimators(context: Context): Boolean {
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!ValueAnimator.areAnimatorsEnabled()) return true
        }
        val durationScale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        durationScale == 0f
    } catch (_: Throwable) {
        false
    }
}

/**
 * Reusable 3D pop modifier for clickable elements inside the vault.
 * At rest: flat 2D (0dp elevation, no shadows, 1.0x scale, 0 translation, 0 rotation).
 * On press: quick 3D pop (~120ms in: lift -2dp, 6dp shadow elevation, 1.03x scale, and up to 4° tilt toward touch point).
 * On release/cancel: smooth spring back (~180ms out) to flat 2D without bounce overshoot.
 * Respects reduce-motion / animator duration scale = 0.
 */
fun Modifier.pressPop3D(
    interactionSource: InteractionSource? = null,
    shape: Shape = RoundedCornerShape(20.dp),
    liftElevation: Dp = 6.dp,
    liftTranslationY: Dp = (-2).dp,
    maxScale: Float = 1.03f,
    maxTiltDegrees: Float = 4f,
    enabled: Boolean = true
): Modifier = composed {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val isSourcePressed by source.collectIsPressedAsState()
    var isPointerPressed by remember { mutableStateOf(false) }
    val isPressed = isSourcePressed || isPointerPressed
    val context = LocalContext.current
    val systemReduceMotion = remember(context) { isReduceMotionOrNoAnimators(context) }
    val reduceMotion = LocalPressPop3DReduceMotionOverride.current ?: systemReduceMotion
    val snapshotObserver = LocalPressPop3DSnapshotObserver.current

    var pressPosition by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(source) {
        source.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    pressPosition = interaction.pressPosition
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    // Retain press position during release spring animation
                }
            }
        }
    }

    val popProgressState = animateFloatAsState(
        targetValue = if (isPressed && enabled) 1f else 0f,
        animationSpec = if (isPressed && enabled) {
            tween(durationMillis = 120, easing = FastOutSlowInEasing)
        } else {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 1400f
            )
        },
        label = "pressPop3DProgress"
    )

    this
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressPosition = down.position
                    isPointerPressed = true
                    waitForUpOrCancellation()
                    isPointerPressed = false
                }
            }
        }
        .graphicsLayer {
            val progress = popProgressState.value
            if (progress > 0.001f) {
                cameraDistance = 12f * density
                this.shape = shape
                this.clip = true

                if (reduceMotion) {
                    scaleX = 1f + 0.01f * progress
                    scaleY = 1f + 0.01f * progress
                    translationY = 0f
                    shadowElevation = 0f
                    rotationX = 0f
                    rotationY = 0f
                } else {
                    scaleX = 1f + (maxScale - 1f) * progress
                    scaleY = 1f + (maxScale - 1f) * progress
                    translationY = liftTranslationY.toPx() * progress
                    shadowElevation = liftElevation.toPx() * progress

                    val press = pressPosition
                    val w = size.width
                    val h = size.height
                    if (press != null && w > 0f && h > 0f) {
                        val cx = w / 2f
                        val cy = h / 2f
                        val normX = ((press.x - cx) / cx).coerceIn(-1f, 1f)
                        val normY = ((press.y - cy) / cy).coerceIn(-1f, 1f)
                        rotationX = -normY * maxTiltDegrees * progress
                        rotationY = normX * maxTiltDegrees * progress
                    } else {
                        rotationX = 0f
                        rotationY = 0f
                    }
                }
            } else {
                scaleX = 1f
                scaleY = 1f
                translationY = 0f
                shadowElevation = 0f
                rotationX = 0f
                rotationY = 0f
            }
            snapshotObserver?.invoke(
                PressPop3DVisualSnapshot(
                    progress = progress,
                    scaleX = scaleX,
                    scaleY = scaleY,
                    translationY = translationY,
                    shadowElevation = shadowElevation,
                    rotationX = rotationX,
                    rotationY = rotationY
                )
            )
        }
}

fun Modifier.pressPop3DClickable(
    interactionSource: MutableInteractionSource? = null,
    shape: Shape = RoundedCornerShape(20.dp),
    liftElevation: Dp = 6.dp,
    liftTranslationY: Dp = (-2).dp,
    maxScale: Float = 1.03f,
    maxTiltDegrees: Float = 4f,
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier = composed {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    this
        .pressPop3D(
            interactionSource = source,
            shape = shape,
            liftElevation = liftElevation,
            liftTranslationY = liftTranslationY,
            maxScale = maxScale,
            maxTiltDegrees = maxTiltDegrees,
            enabled = enabled
        )
        .clickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            onClick = onClick
        )
}

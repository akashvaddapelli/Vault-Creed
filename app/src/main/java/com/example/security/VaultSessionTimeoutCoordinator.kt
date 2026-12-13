package com.example.security

import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay

/**
 * Runs the foreground vault idle timeout loop while protected vault routes are displayed.
 * Keeps re-arming whenever remaining session time is extended by user activity, and locks
 * immediately once remaining time reaches zero or validation fails.
 */
internal suspend fun runVaultIdleTimeoutLoop(
    sessionManager: SessionManager,
    sessionTimeoutSecondsProvider: () -> Int,
    onTimedOut: () -> Unit,
    delayMillis: suspend (Long) -> Unit = { delay(it) }
) {
    fun currentRemainingMs(): Long {
        return try {
            val timeoutSeconds = sessionTimeoutSecondsProvider()
            if (!sessionManager.hasValidVaultSession(timeoutSeconds)) {
                0L
            } else {
                sessionManager.remainingVaultSessionMillis(timeoutSeconds)
            }
        } catch (_: Exception) {
            0L
        }
    }

    var remainingMs = currentRemainingMs()
    if (remainingMs <= 0L) {
        onTimedOut()
        return
    }

    while (remainingMs > 0L) {
        delayMillis(remainingMs)
        val nextRemaining = currentRemainingMs()
        if (nextRemaining <= 0L) {
            onTimedOut()
            break
        } else {
            remainingMs = nextRemaining
        }
    }
}

/**
 * Observes real pointer interactions ([PointerEventType.Press] and [PointerEventType.Scroll])
 * on protected vault content without consuming child events, refreshing the active vault session
 * timestamp only while the session is still valid.
 */
fun Modifier.refreshVaultSessionOnInteraction(
    sessionManager: SessionManager?,
    sessionTimeoutSecondsProvider: () -> Int
): Modifier = composed {
    if (sessionManager == null) {
        this
    } else {
        val currentTimeoutProvider by rememberUpdatedState(sessionTimeoutSecondsProvider)
        this.pointerInput(sessionManager) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) {
                        sessionManager.refreshVaultSessionActivity(currentTimeoutProvider())
                    }
                }
            }
        }
    }
}

package com.example.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import java.util.WeakHashMap

/**
 * Abstraction over Android [Window] FLAG_SECURE operations to allow deterministic unit testing.
 */
interface SecureFlagWindowAdapter {
    fun hasFlagSecure(): Boolean
    fun setFlagSecure(enabled: Boolean)
}

internal class AndroidWindowSecureAdapter(
    private val window: Window
) : SecureFlagWindowAdapter {
    override fun hasFlagSecure(): Boolean {
        return (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
    }

    override fun setFlagSecure(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

/**
 * Reference-counted / token-tracked controller for [WindowManager.LayoutParams.FLAG_SECURE].
 * Ensures that disposing one protected screen or viewer never clears FLAG_SECURE while another
 * protected screen remains active, and restores the pre-existing window flag state once all
 * protected tokens are released.
 */
class SecureWindowFlagController(
    private val windowAdapter: SecureFlagWindowAdapter
) {
    private val lock = Any()
    private val activeTokens = linkedSetOf<String>()
    private var hadFlagSecureInitially = false

    val activeTokenCount: Int
        get() = synchronized(lock) { activeTokens.size }

    fun acquire(token: String) {
        synchronized(lock) {
            if (activeTokens.isEmpty()) {
                hadFlagSecureInitially = windowAdapter.hasFlagSecure()
            }
            activeTokens.add(token)
            windowAdapter.setFlagSecure(true)
        }
    }

    fun release(token: String) {
        synchronized(lock) {
            if (!activeTokens.remove(token)) return
            if (activeTokens.isEmpty() && !hadFlagSecureInitially) {
                windowAdapter.setFlagSecure(false)
            }
        }
    }
}

object SecureWindowFlagRegistry {
    private val lock = Any()
    private val controllersByWindow = WeakHashMap<Window, SecureWindowFlagController>()

    fun acquire(window: Window?, token: String) {
        if (window == null) return
        controllerFor(window).acquire(token)
    }

    fun release(window: Window?, token: String) {
        if (window == null) return
        controllerFor(window).release(token)
    }

    private fun controllerFor(window: Window): SecureWindowFlagController {
        synchronized(lock) {
            return controllersByWindow.getOrPut(window) {
                SecureWindowFlagController(AndroidWindowSecureAdapter(window))
            }
        }
    }
}

tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

@Composable
fun EnforceSecureWindowFlag(tokenKey: String) {
    val context = LocalContext.current
    DisposableEffect(context, tokenKey) {
        val window = context.findHostActivity()?.window
        SecureWindowFlagRegistry.acquire(window, tokenKey)
        onDispose {
            SecureWindowFlagRegistry.release(window, tokenKey)
        }
    }
}

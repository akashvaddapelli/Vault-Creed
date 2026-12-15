package com.example.data.vault.password

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Handles security clipboard actions with auto-clear timers.
 * Prevents copied passwords/sensitive strings from lingering in system clipboard memory.
 */
object ClipboardSecurityManager {

    private var autoClearJob: Job? = null

    fun copyToClipboardAndScheduleClear(
        context: Context,
        label: String,
        sensitiveText: String,
        clearDelayMs: Long = 30_000L,
        scope: CoroutineScope,
        onCleared: () -> Unit
    ) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return

        val clip = ClipData.newPlainText(label, sensitiveText)
        clipboard.setPrimaryClip(clip)

        // Cancel any pending clear job and schedule new one if timeout > 0
        autoClearJob?.cancel()
        autoClearJob = null

        if (clearDelayMs > 0L) {
            autoClearJob = scope.launch(Dispatchers.Main) {
                delay(clearDelayMs)
                try {
                    // Clear clipboard securely if possible
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                        clipboard.clearPrimaryClip()
                    } else {
                        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                    onCleared()
                } catch (_: Exception) {}
            }
        }
    }

    fun cancelPendingClear() {
        autoClearJob?.cancel()
        autoClearJob = null
    }
}

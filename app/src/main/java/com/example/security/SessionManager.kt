package com.example.security

import android.content.Context
import android.os.SystemClock
import com.example.data.storage.contract.SessionStorageService
import com.example.data.storage.impl.SessionStorageServiceImpl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Global Session Manager tracking Application, Vault, Viewer, Clipboard, and Export sessions independently.
 * Integrates with [SessionStorageService] to release ephemeral payloads when sessions terminate.
 */
class SessionManager internal constructor(
    private val sessionStorageService: SessionStorageService,
    private val timeMillisProvider: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val sessionLock = Any()

    private val _isApplicationSessionActive = MutableStateFlow(false)
    val isApplicationSessionActive = _isApplicationSessionActive.asStateFlow()

    private val _isVaultSessionActive = MutableStateFlow(false)
    val isVaultSessionActive = _isVaultSessionActive.asStateFlow()

    private val _activeViewerSessionId = MutableStateFlow<String?>(null)
    val activeViewerSessionId = _activeViewerSessionId.asStateFlow()

    private val _isClipboardSessionActive = MutableStateFlow(false)
    val isClipboardSessionActive = _isClipboardSessionActive.asStateFlow()

    private val _isExportSessionActive = MutableStateFlow(false)
    val isExportSessionActive = _isExportSessionActive.asStateFlow()

    private var appSessionId = UUID.randomUUID().toString()
    private var vaultSessionId = UUID.randomUUID().toString()
    @Volatile
    private var vaultSessionLastActivityMs: Long = 0L
    @Volatile
    private var appBackgroundedAtMs: Long = 0L

    fun getAppSessionId(): String = appSessionId
    fun getVaultSessionId(): String = vaultSessionId

    fun startApplicationSession() {
        synchronized(sessionLock) {
            appSessionId = UUID.randomUUID().toString()
            appBackgroundedAtMs = 0L
            _isApplicationSessionActive.value = true
        }
    }

    fun lockApplicationSessionNow() {
        synchronized(sessionLock) {
            _isApplicationSessionActive.value = false
            appBackgroundedAtMs = 0L
            lockVaultSessionNow()
        }
    }

    suspend fun invalidateApplicationSession() {
        val currentAppSessionId = synchronized(sessionLock) {
            _isApplicationSessionActive.value = false
            appBackgroundedAtMs = 0L
            appSessionId
        }
        invalidateVaultSession()
        sessionStorageService.releaseSession(currentAppSessionId)
    }

    fun startVaultSession() {
        synchronized(sessionLock) {
            if (!_isApplicationSessionActive.value) {
                lockVaultSessionNow()
                return
            }
            vaultSessionId = UUID.randomUUID().toString()
            vaultSessionLastActivityMs = timeMillisProvider()
            appBackgroundedAtMs = 0L
            _isVaultSessionActive.value = true
        }
    }

    fun lockVaultSessionNow() {
        synchronized(sessionLock) {
            _isVaultSessionActive.value = false
            vaultSessionLastActivityMs = 0L
            _activeViewerSessionId.value = null
        }
    }

    suspend fun invalidateVaultSession() {
        val (currentVaultSessionId, currentViewerId) = synchronized(sessionLock) {
            _isVaultSessionActive.value = false
            vaultSessionLastActivityMs = 0L
            val viewer = _activeViewerSessionId.value
            _activeViewerSessionId.value = null
            vaultSessionId to viewer
        }
        sessionStorageService.releaseSession(currentVaultSessionId)
        if (currentViewerId != null) {
            sessionStorageService.releaseSession(currentViewerId)
        }
    }

    fun recordAppBackgrounded() {
        try {
            synchronized(sessionLock) {
                if (_isApplicationSessionActive.value || _isVaultSessionActive.value) {
                    appBackgroundedAtMs = timeMillisProvider()
                }
            }
        } catch (_: Exception) {
            lockApplicationSessionNow()
        }
    }

    /**
     * Validates application and vault sessions on foreground resume (fail closed).
     * Returns true only if both application and vault sessions remain valid and unexpired.
     */
    fun validateSessionOnForeground(
        autoLockTimeoutSeconds: Int? = null,
        sessionTimeoutSeconds: Int? = null
    ): Boolean {
        return try {
            synchronized(sessionLock) {
                val backgroundedAt = appBackgroundedAtMs
                appBackgroundedAtMs = 0L
                if (backgroundedAt > 0L && autoLockTimeoutSeconds != null && _isApplicationSessionActive.value) {
                    if (autoLockTimeoutSeconds <= 0) {
                        lockApplicationSessionNow()
                        return false
                    }
                    val backgroundElapsedMs = timeMillisProvider() - backgroundedAt
                    val maxBackgroundMs = autoLockTimeoutSeconds.toLong() * 1000L
                    if (backgroundElapsedMs < 0L || backgroundElapsedMs >= maxBackgroundMs) {
                        lockApplicationSessionNow()
                        return false
                    }
                }
                hasValidVaultSession(sessionTimeoutSeconds)
            }
        } catch (_: Exception) {
            lockApplicationSessionNow()
            false
        }
    }

    /**
     * Centralized application session check (fail closed).
     */
    fun hasValidApplicationSession(): Boolean {
        return try {
            synchronized(sessionLock) {
                _isApplicationSessionActive.value
            }
        } catch (_: Exception) {
            lockApplicationSessionNow()
            false
        }
    }

    /**
     * Centralized vault access authorization check (fail closed).
     * Requires both an active application session and an active, unexpired vault session.
     */
    fun hasValidVaultSession(sessionTimeoutSeconds: Int? = null): Boolean {
        return try {
            synchronized(sessionLock) {
                if (!_isApplicationSessionActive.value || !_isVaultSessionActive.value) {
                    return false
                }
                if (sessionTimeoutSeconds != null) {
                    if (sessionTimeoutSeconds <= 0) {
                        lockVaultSessionNow()
                        return false
                    }
                    val elapsedMs = timeMillisProvider() - vaultSessionLastActivityMs
                    val maxIdleMs = sessionTimeoutSeconds.toLong() * 1000L
                    if (elapsedMs < 0L || elapsedMs >= maxIdleMs) {
                        lockVaultSessionNow()
                        return false
                    }
                }
                true
            }
        } catch (_: Exception) {
            lockVaultSessionNow()
            false
        }
    }

    fun remainingVaultSessionMillis(sessionTimeoutSeconds: Int): Long {
        return try {
            synchronized(sessionLock) {
                if (!hasValidVaultSession(sessionTimeoutSeconds)) {
                    0L
                } else {
                    val elapsedMs = timeMillisProvider() - vaultSessionLastActivityMs
                    (sessionTimeoutSeconds.toLong() * 1000L - elapsedMs).coerceAtLeast(0L)
                }
            }
        } catch (_: Exception) {
            lockVaultSessionNow()
            0L
        }
    }

    /**
     * Refreshes the active vault session idle timestamp only if the session is currently valid.
     */
    fun refreshVaultSessionActivity(sessionTimeoutSeconds: Int? = null): Boolean {
        return try {
            synchronized(sessionLock) {
                if (!hasValidVaultSession(sessionTimeoutSeconds)) {
                    false
                } else {
                    vaultSessionLastActivityMs = timeMillisProvider()
                    true
                }
            }
        } catch (_: Exception) {
            lockVaultSessionNow()
            false
        }
    }

    fun startViewerSession(): String {
        val viewerId = UUID.randomUUID().toString()
        _activeViewerSessionId.value = viewerId
        return viewerId
    }

    suspend fun invalidateViewerSession() {
        val viewerId = _activeViewerSessionId.value
        if (viewerId != null) {
            sessionStorageService.releaseSession(viewerId)
            _activeViewerSessionId.value = null
        }
    }

    fun startClipboardSession() {
        _isClipboardSessionActive.value = true
    }

    fun invalidateClipboardSession() {
        _isClipboardSessionActive.value = false
    }

    fun startExportSession() {
        _isExportSessionActive.value = true
    }

    fun invalidateExportSession() {
        _isExportSessionActive.value = false
    }

    suspend fun purgeAll() {
        invalidateApplicationSession()
        sessionStorageService.purgeAllEphemeralData()
    }

    companion object {
        @Volatile
        private var INSTANCE: SessionManager? = null

        fun getInstance(context: Context): SessionManager {
            return INSTANCE ?: synchronized(this) {
                val service = SessionStorageServiceImpl()
                SessionManager(service).also { INSTANCE = it }
            }
        }
    }
}

package com.example.security

import android.content.Context
import com.example.data.storage.contract.SessionStorageService
import com.example.data.storage.impl.SessionStorageServiceImpl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Global Session Manager tracking Application, Vault, Viewer, Clipboard, and Export sessions independently.
 * Integrates with [SessionStorageService] to release ephemeral payloads when sessions terminate.
 */
class SessionManager private constructor(
    private val sessionStorageService: SessionStorageService
) {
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

    fun getAppSessionId(): String = appSessionId
    fun getVaultSessionId(): String = vaultSessionId

    fun startApplicationSession() {
        appSessionId = UUID.randomUUID().toString()
        _isApplicationSessionActive.value = true
    }

    suspend fun invalidateApplicationSession() {
        _isApplicationSessionActive.value = false
        invalidateVaultSession()
        sessionStorageService.releaseSession(appSessionId)
    }

    fun startVaultSession() {
        vaultSessionId = UUID.randomUUID().toString()
        _isVaultSessionActive.value = true
    }

    suspend fun invalidateVaultSession() {
        _isVaultSessionActive.value = false
        sessionStorageService.releaseSession(vaultSessionId)
        invalidateViewerSession()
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

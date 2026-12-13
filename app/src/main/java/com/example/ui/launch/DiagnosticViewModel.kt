package com.example.ui.launch

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import androidx.lifecycle.viewModelScope
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.KeystoreHelper
import com.example.security.RecoveryCodeManager
import com.example.security.SessionManager
import com.example.security.TotpManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DiagnosticUiState(
    val template: DiagnosticTemplate = DiagnosticTemplate.getRandomTemplate(),
    val diagnosticCode: String = "",
    val isLockedOut: Boolean = false,
    val isAuthenticated: Boolean = false,
    val isVerifying: Boolean = false,
    val isRetryClickable: Boolean = true,
    val retryMessage: String? = null,
    val errorMessage: String? = null
)

class DiagnosticViewModel(
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager? = null,
    private val auditLogService: AuditLogService? = null,
    private val auditLogServiceProvider: (() -> AuditLogService?)? = null,
    private val timeSecondsProvider: () -> Long = { System.currentTimeMillis() / 1000L }
) : ViewModel() {

    private val _uiState = MutableStateFlow(DiagnosticUiState())
    val uiState: StateFlow<DiagnosticUiState> = _uiState.asStateFlow()

    init {
        checkLockoutStatus()
    }

    /**
     * Checks if the app is currently in a 30-second lockout period following a failed attempt.
     */
    fun checkLockoutStatus() {
        if (securityPreferences.isLockedOut()) {
            _uiState.update { it.copy(isLockedOut = true) }
        } else {
            _uiState.update { 
                it.copy(
                    isLockedOut = false,
                    template = DiagnosticTemplate.getRandomTemplate()
                ) 
            }
        }
    }

    private fun resolveAuditLogService(): AuditLogService? {
        return auditLogServiceProvider?.invoke() ?: auditLogService
    }

    fun onCodeChanged(newCode: String) {
        val uppercase = newCode.uppercase()
        val filtered = uppercase.filter { it in '0'..'9' || it in 'A'..'Z' || it == '-' }.take(14)
        val sanitized = if (filtered.all { it in '0'..'9' } && filtered.length != 12) {
            filtered.take(6)
        } else {
            filtered
        }
        _uiState.update { it.copy(diagnosticCode = sanitized, errorMessage = null) }
    }

    fun onRetryClicked() {
        // Non-functional as required - simulates system check attempt
        _uiState.update { 
            it.copy(
                retryMessage = "Diagnostic service busy. Please enter validation code.",
                template = DiagnosticTemplate.getRandomTemplate()
            ) 
        }
    }

    fun clearRetryMessage() {
        _uiState.update { it.copy(retryMessage = null) }
    }

    /**
     * Verifies the entered 6-digit Diagnostic Validation Code against the stored TOTP secret,
     * or accepts a single-use recovery code (XXXX-XXXX-XXXX) to allow authenticator reset.
     * Fails closed on missing/corrupted/undecryptable secrets, invalid Base32, or invalid code inputs.
     * Memory for code is cleared immediately after capture.
     */
    fun verifyDiagnosticCode(onSuccess: () -> Unit, onFailure: () -> Unit) {
        verifyDiagnosticCode(_uiState.value.diagnosticCode, onSuccess, onRecoveryAccepted = {}, onFailure = onFailure)
    }

    fun verifyDiagnosticCode(
        onSuccess: () -> Unit,
        onRecoveryAccepted: () -> Unit,
        onFailure: () -> Unit
    ) {
        verifyDiagnosticCode(_uiState.value.diagnosticCode, onSuccess, onRecoveryAccepted, onFailure)
    }

    internal fun verifyDiagnosticCode(
        enteredCode: String,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ) {
        verifyDiagnosticCode(enteredCode, onSuccess, onRecoveryAccepted = {}, onFailure = onFailure)
    }

    internal fun verifyDiagnosticCode(
        enteredCode: String,
        onSuccess: () -> Unit,
        onRecoveryAccepted: () -> Unit,
        onFailure: () -> Unit
    ) {
        // Clear sensitive code from state memory immediately
        _uiState.update { it.copy(diagnosticCode = "", isVerifying = true, errorMessage = null) }

        val cleanRecovery = RecoveryCodeManager.normalizeCode(enteredCode)
        if (RecoveryCodeManager.isValidFormat(cleanRecovery)) {
            val isRecoveryValid = securityPreferences.verifyAndConsumeRecoveryCode(cleanRecovery)
            if (isRecoveryValid) {
                securityPreferences.lastFailedAttemptTimestamp = 0L
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        resolveAuditLogService()?.logEvent(
                            eventType = AuditEventType.RECOVERY_CODE_USAGE,
                            description = "Recovery code used for authenticator reset.",
                            severity = AuditLogSeverity.WARNING
                        )
                    }
                }
                _uiState.update {
                    it.copy(
                        isVerifying = false,
                        isAuthenticated = false,
                        errorMessage = null
                    )
                }
                onRecoveryAccepted()
                return
            } else {
                sessionManager?.lockApplicationSessionNow()
                _uiState.update {
                    it.copy(
                        isVerifying = false,
                        isAuthenticated = false,
                        errorMessage = "Invalid diagnostic validation code."
                    )
                }
                securityPreferences.lastFailedAttemptTimestamp = System.currentTimeMillis()
                onFailure()
                return
            }
        }

        var failureMessage: String? = null
        val isCodeFormatValid = enteredCode.length == 6 && enteredCode.all { it in '0'..'9' }
        val isValid = if (!isCodeFormatValid) {
            failureMessage = "Enter a valid 6-digit validation code."
            false
        } else {
            when (val secretResult = securityPreferences.getTotpSecretResult()) {
                is KeystoreHelper.DecryptionResult.Success -> {
                    val secret = secretResult.plaintext
                    if (!TotpManager.isValidSecret(secret)) {
                        failureMessage = "Authenticator configuration is invalid or unavailable."
                        false
                    } else if (TotpManager.verifyCode(
                            secretKey = secret,
                            userInputCode = enteredCode,
                            timeSeconds = timeSecondsProvider()
                        )
                    ) {
                        true
                    } else {
                        failureMessage = "Invalid diagnostic validation code."
                        false
                    }
                }
                is KeystoreHelper.DecryptionResult.Failure.MissingOrEmpty,
                is KeystoreHelper.DecryptionResult.Failure.MalformedCiphertext,
                is KeystoreHelper.DecryptionResult.Failure.DecryptionFailed -> {
                    failureMessage = "Authenticator configuration is unavailable or corrupted."
                    false
                }
            }
        }

        if (isValid) {
            securityPreferences.lastFailedAttemptTimestamp = 0L
            sessionManager?.startApplicationSession()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.TOTP_SUCCESS,
                        description = "Diagnostic validation code verified successfully.",
                        severity = AuditLogSeverity.INFO
                    )
                }
            }
            _uiState.update {
                it.copy(
                    isVerifying = false,
                    isAuthenticated = true,
                    errorMessage = null
                )
            }
            onSuccess()
        } else {
            sessionManager?.lockApplicationSessionNow()
            _uiState.update {
                it.copy(
                    isVerifying = false,
                    isAuthenticated = false,
                    errorMessage = failureMessage
                )
            }
            // Record failed attempt timestamp for 30s lockout
            securityPreferences.lastFailedAttemptTimestamp = System.currentTimeMillis()
            onFailure()
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(DiagnosticViewModel::class.java)) {
                val appContext = context.applicationContext
                return DiagnosticViewModel(
                    securityPreferences = SecurityPreferences(appContext),
                    sessionManager = SessionManager.getInstance(appContext),
                    auditLogServiceProvider = {
                        AuditLogServiceImpl(VaultDatabase.liveAuditLogDao(appContext), appContext)
                    }
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}

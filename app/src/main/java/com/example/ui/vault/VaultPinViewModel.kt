package com.example.ui.vault

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import com.example.domain.PinValidator
import com.example.security.PinHasher
import com.example.security.SessionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

import androidx.lifecycle.viewModelScope
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.RecoveryCodeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class ForgotPinStep {
    ENTER_RECOVERY_CODE,
    SET_NEW_PIN
}

data class VaultPinUiState(
    val pinInput: String = "",
    val errorMessage: String? = null,
    val triggerShake: Boolean = false,
    val isUnlocking: Boolean = false,
    val showForgotPinDialog: Boolean = false,
    val forgotPinStep: ForgotPinStep = ForgotPinStep.ENTER_RECOVERY_CODE,
    val recoveryCodeInput: String = "",
    val newPinInput: String = "",
    val confirmPinInput: String = "",
    val forgotPinError: String? = null,
    val isLockedOut: Boolean = false
)

class VaultPinViewModel(
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager? = null,
    private val auditLogService: AuditLogService? = null,
    private val auditLogServiceProvider: (() -> AuditLogService?)? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(VaultPinUiState())
    val uiState: StateFlow<VaultPinUiState> = _uiState.asStateFlow()

    fun onPinNumberClick(digit: String) {
        if (digit.length != 1 || !digit[0].isDigit()) return
        if (_uiState.value.pinInput.length < PinValidator.MAX_DIGITS) {
            _uiState.update { 
                it.copy(
                    pinInput = it.pinInput + digit,
                    errorMessage = null,
                    triggerShake = false
                ) 
            }
        }
    }

    fun onPinBackspace() {
        if (_uiState.value.pinInput.isNotEmpty()) {
            _uiState.update { 
                it.copy(
                    pinInput = it.pinInput.dropLast(1),
                    errorMessage = null,
                    triggerShake = false
                ) 
            }
        }
    }

    fun onPinClear() {
        _uiState.update { 
            it.copy(
                pinInput = "",
                errorMessage = null,
                triggerShake = false
            ) 
        }
    }

    fun resetPinState() {
        _uiState.update { 
            VaultPinUiState()
        }
    }

    /**
     * Verifies user-entered PIN against stored PBKDF2 hash & salt.
     * Memory for entered PIN is zeroized/cleared immediately after verification.
     */
    fun unlockVault(onSuccess: () -> Unit) {
        if (securityPreferences.isLockedOut()) {
            sessionManager?.lockVaultSessionNow()
            _uiState.update {
                it.copy(
                    pinInput = "",
                    isLockedOut = true,
                    errorMessage = "Temporary lockout active. Try again later.",
                    triggerShake = true
                )
            }
            return
        }
        val enteredPin = _uiState.value.pinInput
        if (enteredPin.isEmpty()) return

        _uiState.update { it.copy(isUnlocking = true) }

        val isValid = try {
            val salt = securityPreferences.pinSalt
            val hash = securityPreferences.pinHash
            PinHasher.verifyPin(enteredPin, salt, hash)
        } catch (_: Exception) {
            false
        }

        // Zeroize PIN input in state immediately
        _uiState.update { it.copy(pinInput = "", isUnlocking = false) }

        if (isValid) {
            securityPreferences.lastFailedAttemptTimestamp = 0L
            sessionManager?.startVaultSession()
            _uiState.update { it.copy(errorMessage = null, isLockedOut = false, triggerShake = false) }
            onSuccess()
        } else {
            sessionManager?.lockVaultSessionNow()
            // Show generic non-revealing error message as mandated
            _uiState.update { 
                it.copy(
                    errorMessage = "Unable to unlock Vault.",
                    triggerShake = true
                ) 
            }
        }
    }

    private fun resolveAuditLogService(): AuditLogService? {
        return auditLogServiceProvider?.invoke() ?: auditLogService
    }

    fun checkLockoutStatus() {
        val locked = securityPreferences.isLockedOut()
        _uiState.update { it.copy(isLockedOut = locked) }
    }

    fun onForgotPinClicked() {
        if (securityPreferences.isLockedOut()) {
            _uiState.update { 
                it.copy(
                    isLockedOut = true,
                    errorMessage = "Temporary lockout active. Try again later.",
                    triggerShake = true
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                showForgotPinDialog = true,
                forgotPinStep = ForgotPinStep.ENTER_RECOVERY_CODE,
                recoveryCodeInput = "",
                newPinInput = "",
                confirmPinInput = "",
                forgotPinError = null
            )
        }
    }

    fun onDismissForgotPinDialog() {
        _uiState.update {
            it.copy(
                showForgotPinDialog = false,
                recoveryCodeInput = "",
                newPinInput = "",
                confirmPinInput = "",
                forgotPinError = null
            )
        }
    }

    fun onRecoveryCodeInputChanged(code: String) {
        val filtered = code.uppercase().filter { it in '0'..'9' || it in 'A'..'Z' || it == '-' }.take(14)
        _uiState.update { it.copy(recoveryCodeInput = filtered, forgotPinError = null) }
    }

    fun onNewPinInputChanged(pin: String) {
        val digits = pin.filter { it.isDigit() }.take(PinValidator.MAX_DIGITS)
        _uiState.update { it.copy(newPinInput = digits, forgotPinError = null) }
    }

    fun onConfirmPinInputChanged(pin: String) {
        val digits = pin.filter { it.isDigit() }.take(PinValidator.MAX_DIGITS)
        _uiState.update { it.copy(confirmPinInput = digits, forgotPinError = null) }
    }

    fun verifyRecoveryCodeForPinReset() {
        if (securityPreferences.isLockedOut()) {
            _uiState.update { 
                it.copy(
                    forgotPinError = "Temporary lockout active. Try again later.",
                    isLockedOut = true
                ) 
            }
            return
        }

        val raw = _uiState.value.recoveryCodeInput
        val clean = RecoveryCodeManager.normalizeCode(raw)
        if (clean.isBlank() || !RecoveryCodeManager.isValidFormat(clean)) {
            _uiState.update { it.copy(forgotPinError = "Enter a valid recovery code (XXXX-XXXX-XXXX).") }
            return
        }

        val isValid = securityPreferences.verifyAndConsumeRecoveryCode(clean)
        if (isValid) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.RECOVERY_CODE_USAGE,
                        description = "Recovery code used to reset Vault PIN.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
            }
            _uiState.update { 
                it.copy(
                    forgotPinStep = ForgotPinStep.SET_NEW_PIN,
                    forgotPinError = null,
                    recoveryCodeInput = ""
                ) 
            }
        } else {
            securityPreferences.lastFailedAttemptTimestamp = System.currentTimeMillis()
            _uiState.update { 
                it.copy(
                    forgotPinError = "Invalid recovery code.",
                    isLockedOut = true
                ) 
            }
        }
    }

    fun submitNewPinFromRecovery(onSuccess: () -> Unit) {
        val newPin = _uiState.value.newPinInput
        val confirmPin = _uiState.value.confirmPinInput

        val pinError = PinValidator.getPinError(newPin)
        if (pinError != null) {
            _uiState.update { it.copy(forgotPinError = pinError) }
            return
        }

        val confirmError = PinValidator.getConfirmPinError(newPin, confirmPin)
        if (confirmError != null) {
            _uiState.update { it.copy(forgotPinError = confirmError) }
            return
        }

        val salt = PinHasher.generateSalt()
        val hash = PinHasher.hashPin(newPin, salt)

        securityPreferences.pinSalt = salt
        securityPreferences.pinHash = hash
        securityPreferences.lastFailedAttemptTimestamp = 0L

        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                resolveAuditLogService()?.logEvent(
                    eventType = AuditEventType.VAULT_PIN_SUCCESS,
                    description = "Vault PIN reset via recovery code.",
                    severity = AuditLogSeverity.WARNING
                )
            }
        }

        sessionManager?.startVaultSession()
        _uiState.update { VaultPinUiState() }
        onSuccess()
    }

    fun clearShakeTrigger() {
        _uiState.update { it.copy(triggerShake = false) }
    }

    override fun onCleared() {
        super.onCleared()
        resetPinState()
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(VaultPinViewModel::class.java)) {
                val appContext = context.applicationContext
                return VaultPinViewModel(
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

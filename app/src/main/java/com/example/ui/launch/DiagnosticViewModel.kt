package com.example.ui.launch

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import com.example.security.TotpManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DiagnosticUiState(
    val template: DiagnosticTemplate = DiagnosticTemplate.getRandomTemplate(),
    val diagnosticCode: String = "",
    val isLockedOut: Boolean = false,
    val isAuthenticated: Boolean = false,
    val isVerifying: Boolean = false,
    val isRetryClickable: Boolean = true,
    val retryMessage: String? = null
)

class DiagnosticViewModel(
    private val securityPreferences: SecurityPreferences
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

    fun onCodeChanged(newCode: String) {
        val filtered = newCode.filter { it.isDigit() }.take(6)
        _uiState.update { it.copy(diagnosticCode = filtered) }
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
     * Verifies the entered 6-digit Diagnostic Validation Code against the stored TOTP secret.
     * Memory for code is zeroized/cleared immediately after validation.
     */
    fun verifyDiagnosticCode(onSuccess: () -> Unit, onFailure: () -> Unit) {
        val codeToVerify = _uiState.value.diagnosticCode.trim()
        if (codeToVerify.length != 6) return

        _uiState.update { it.copy(isVerifying = true) }

        val totpSecret = securityPreferences.totpSecret
        val isValid = TotpManager.verifyCode(totpSecret, codeToVerify)

        // Clear sensitive code from state memory immediately
        _uiState.update { it.copy(diagnosticCode = "", isVerifying = false) }

        if (isValid) {
            _uiState.update { it.copy(isAuthenticated = true) }
            onSuccess()
        } else {
            // Record failed attempt timestamp for 30s lockout
            securityPreferences.lastFailedAttemptTimestamp = System.currentTimeMillis()
            onFailure()
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(DiagnosticViewModel::class.java)) {
                return DiagnosticViewModel(SecurityPreferences(context.applicationContext)) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}

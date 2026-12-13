package com.example.ui.launch

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import com.example.security.KeystoreHelper
import com.example.security.SessionManager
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
    val retryMessage: String? = null,
    val errorMessage: String? = null
)

class DiagnosticViewModel(
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager? = null,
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

    fun onCodeChanged(newCode: String) {
        val filtered = newCode.filter { it in '0'..'9' }.take(6)
        _uiState.update { it.copy(diagnosticCode = filtered, errorMessage = null) }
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
     * Fails closed on missing/corrupted/undecryptable secrets, invalid Base32, or invalid code inputs.
     * Memory for code is cleared immediately after capture.
     */
    fun verifyDiagnosticCode(onSuccess: () -> Unit, onFailure: () -> Unit) {
        verifyDiagnosticCode(_uiState.value.diagnosticCode, onSuccess, onFailure)
    }

    internal fun verifyDiagnosticCode(
        enteredCode: String,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ) {
        // Clear sensitive code from state memory immediately
        _uiState.update { it.copy(diagnosticCode = "", isVerifying = true, errorMessage = null) }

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
            sessionManager?.startApplicationSession()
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
                    sessionManager = SessionManager.getInstance(appContext)
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}

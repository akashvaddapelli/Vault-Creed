package com.example.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import com.example.domain.EmailValidator
import com.example.domain.PinValidator
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.RecoveryCodeManager
import com.example.security.TotpManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class OnboardingViewModel(
    private val securityPreferences: SecurityPreferences,
    private val timeSecondsProvider: () -> Long = { System.currentTimeMillis() / 1000L }
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        OnboardingUiState(
            isOnboardingCompleted = securityPreferences.isOnboardingCompleted,
            recoveryEmail = securityPreferences.recoveryEmail
        )
    )
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        // Generate initial TOTP secret and recovery codes if not yet set
        initializeSecurityParameters()
    }

    private fun initializeSecurityParameters() {
        var secret = when (val result = securityPreferences.getTotpSecretResult()) {
            is KeystoreHelper.DecryptionResult.Success -> {
                if (TotpManager.isValidSecret(result.plaintext)) result.plaintext else ""
            }
            is KeystoreHelper.DecryptionResult.Failure -> ""
        }
        if (secret.isEmpty()) {
            secret = TotpManager.generateSecretKey(16)
        }
        val codes = RecoveryCodeManager.generateRecoveryCodes(5)

        _uiState.update {
            it.copy(
                totpSecret = secret,
                recoveryCodes = codes
            )
        }
    }

    // Step 1: Welcome
    fun onGetStarted() {
        _uiState.update { it.copy(currentStep = OnboardingStep.RECOVERY_EMAIL) }
    }

    // Step 2: Recovery Email
    fun onEmailChanged(email: String) {
        _uiState.update {
            it.copy(
                recoveryEmail = email,
                emailError = null
            )
        }
    }

    fun submitEmail(): Boolean {
        val email = _uiState.value.recoveryEmail
        val error = EmailValidator.getValidationMessage(email)
        if (error != null) {
            _uiState.update { it.copy(emailError = error) }
            return false
        }
        // Save recovery email
        securityPreferences.recoveryEmail = email.trim()
        _uiState.update {
            it.copy(
                emailError = null,
                currentStep = OnboardingStep.CREATE_PIN
            )
        }
        return true
    }

    // Step 3: Vault PIN
    fun onPinChanged(pin: String) {
        // Filter numbers only and restrict max length to 12
        val digitsOnly = pin.filter { it.isDigit() }.take(PinValidator.MAX_DIGITS)
        _uiState.update {
            it.copy(
                pin = digitsOnly,
                pinError = null
            )
        }
    }

    fun togglePinMask() {
        _uiState.update { it.copy(pinMasked = !it.pinMasked) }
    }

    fun submitPin(): Boolean {
        val pin = _uiState.value.pin
        val error = PinValidator.getPinError(pin)
        if (error != null) {
            _uiState.update { it.copy(pinError = error) }
            return false
        }
        _uiState.update {
            it.copy(
                pinError = null,
                currentStep = OnboardingStep.CONFIRM_PIN
            )
        }
        return true
    }

    // Step 4: Confirm Vault PIN
    fun onConfirmPinChanged(confirmPin: String) {
        val digitsOnly = confirmPin.filter { it.isDigit() }.take(PinValidator.MAX_DIGITS)
        _uiState.update {
            it.copy(
                confirmPin = digitsOnly,
                pinError = null
            )
        }
    }

    fun submitConfirmPin(): Boolean {
        val state = _uiState.value
        val error = PinValidator.getConfirmPinError(state.pin, state.confirmPin)
        if (error != null) {
            _uiState.update { it.copy(pinError = error) }
            return false
        }
        
        // Hash PIN securely and store salt & hash
        val salt = PinHasher.generateSalt()
        val hash = PinHasher.hashPin(state.pin, salt)
        securityPreferences.pinSalt = salt
        securityPreferences.pinHash = hash

        _uiState.update {
            it.copy(
                pin = "",
                confirmPin = "",
                pinError = null,
                currentStep = OnboardingStep.RECOVERY_CODES
            )
        }
        return true
    }

    // Step 5: Recovery Codes
    fun toggleHasSavedRecoveryCodes(checked: Boolean) {
        _uiState.update { it.copy(hasSavedRecoveryCodes = checked) }
    }

    fun submitRecoveryCodes(): Boolean {
        if (!_uiState.value.hasSavedRecoveryCodes) {
            _uiState.update { it.copy(snackbarMessage = "Please confirm that you have safely stored your recovery codes.") }
            return false
        }
        securityPreferences.saveRecoveryCodes(_uiState.value.recoveryCodes)
        _uiState.update { it.copy(currentStep = OnboardingStep.TOTP_SETUP) }
        return true
    }

    // Step 6: Microsoft Authenticator TOTP
    fun onTotpCodeChanged(code: String) {
        val digitsOnly = code.filter { it in '0'..'9' }.take(6)
        _uiState.update {
            it.copy(
                totpVerificationCode = digitsOnly,
                totpError = null
            )
        }
    }

    fun verifyTotp(): Boolean {
        val state = _uiState.value
        val secret = state.totpSecret
        val inputCode = state.totpVerificationCode

        if (inputCode.length != 6 || !inputCode.all { it in '0'..'9' }) {
            securityPreferences.isTotpVerified = false
            _uiState.update {
                it.copy(
                    isTotpVerified = false,
                    totpError = "Please enter the full 6-digit code from Microsoft Authenticator."
                )
            }
            return false
        }

        if (!TotpManager.isValidSecret(secret)) {
            securityPreferences.isTotpVerified = false
            _uiState.update {
                it.copy(
                    isTotpVerified = false,
                    totpError = "Authenticator setup key is invalid. Please restart setup."
                )
            }
            return false
        }

        val isValid = TotpManager.verifyCode(secret, inputCode, timeSecondsProvider())
        if (isValid) {
            return try {
                securityPreferences.totpSecret = secret
                securityPreferences.isTotpVerified = true
                _uiState.update {
                    it.copy(
                        isTotpVerified = true,
                        totpError = null,
                        currentStep = OnboardingStep.FINISH
                    )
                }
                true
            } catch (_: Exception) {
                securityPreferences.isTotpVerified = false
                _uiState.update {
                    it.copy(
                        isTotpVerified = false,
                        totpError = "Unable to securely save authenticator configuration. Please try again."
                    )
                }
                false
            }
        } else {
            securityPreferences.isTotpVerified = false
            _uiState.update {
                it.copy(
                    isTotpVerified = false,
                    totpError = "Invalid verification code. Please check your authenticator app and try again."
                )
            }
            return false
        }
    }

    // Step 7: Finish
    fun completeOnboarding() {
        securityPreferences.isOnboardingCompleted = true
        _uiState.update {
            it.copy(
                pin = "",
                confirmPin = "",
                pinError = null,
                totpVerificationCode = "",
                totpError = null,
                isOnboardingCompleted = true
            )
        }
    }

    // Navigation back
    fun navigateBack() {
        val current = _uiState.value.currentStep
        val previousStep = when (current) {
            OnboardingStep.WELCOME -> OnboardingStep.WELCOME
            OnboardingStep.RECOVERY_EMAIL -> OnboardingStep.WELCOME
            OnboardingStep.CREATE_PIN -> OnboardingStep.RECOVERY_EMAIL
            OnboardingStep.CONFIRM_PIN -> OnboardingStep.CREATE_PIN
            OnboardingStep.RECOVERY_CODES -> OnboardingStep.CREATE_PIN
            OnboardingStep.TOTP_SETUP -> OnboardingStep.RECOVERY_CODES
            OnboardingStep.FINISH -> OnboardingStep.TOTP_SETUP
        }
        _uiState.update {
            when (current) {
                OnboardingStep.CONFIRM_PIN -> it.copy(
                    currentStep = previousStep,
                    confirmPin = "",
                    pinError = null
                )
                OnboardingStep.RECOVERY_CODES -> it.copy(
                    currentStep = previousStep,
                    pin = "",
                    confirmPin = "",
                    pinError = null
                )
                else -> it.copy(currentStep = previousStep)
            }
        }
    }

    // Re-run onboarding (Reset)
    fun resetOnboarding() {
        securityPreferences.resetAll()
        val newSecret = TotpManager.generateSecretKey(16)
        val newCodes = RecoveryCodeManager.generateRecoveryCodes(5)

        _uiState.update {
            OnboardingUiState(
                currentStep = OnboardingStep.WELCOME,
                totpSecret = newSecret,
                recoveryCodes = newCodes,
                isOnboardingCompleted = false
            )
        }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        _uiState.update {
            it.copy(
                pin = "",
                confirmPin = "",
                totpVerificationCode = "",
                totpSecret = ""
            )
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val prefs = SecurityPreferences(context.applicationContext)
            return OnboardingViewModel(prefs) as T
        }
    }
}

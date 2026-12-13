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

data class VaultPinUiState(
    val pinInput: String = "",
    val errorMessage: String? = null,
    val triggerShake: Boolean = false,
    val isUnlocking: Boolean = false
)

class VaultPinViewModel(
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager? = null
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
            sessionManager?.startVaultSession()
            _uiState.update { it.copy(errorMessage = null, triggerShake = false) }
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
                    sessionManager = SessionManager.getInstance(appContext)
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}

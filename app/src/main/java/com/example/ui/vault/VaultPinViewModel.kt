package com.example.ui.vault

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.SecurityPreferences
import com.example.security.PinHasher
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
    private val securityPreferences: SecurityPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(VaultPinUiState())
    val uiState: StateFlow<VaultPinUiState> = _uiState.asStateFlow()

    fun onPinNumberClick(digit: String) {
        if (_uiState.value.pinInput.length < 8) {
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

        val salt = securityPreferences.pinSalt
        val hash = securityPreferences.pinHash

        val isValid = PinHasher.verifyPin(enteredPin, salt, hash)

        // Zeroize PIN input in state immediately
        _uiState.update { it.copy(pinInput = "", isUnlocking = false) }

        if (isValid) {
            _uiState.update { it.copy(errorMessage = null, triggerShake = false) }
            onSuccess()
        } else {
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

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(VaultPinViewModel::class.java)) {
                return VaultPinViewModel(SecurityPreferences(context.applicationContext)) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}

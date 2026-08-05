package com.example.domain

/**
 * Validates Vault PIN requirements (digits only, min 6 digits, max 12 digits).
 */
object PinValidator {

    const val MIN_DIGITS = 6
    const val MAX_DIGITS = 12

    fun isValidPin(pin: String): Boolean {
        return pin.length in MIN_DIGITS..MAX_DIGITS && pin.all { it.isDigit() }
    }

    fun getPinError(pin: String): String? {
        if (pin.isEmpty()) {
            return "Vault PIN is required."
        }
        if (!pin.all { it.isDigit() }) {
            return "PIN must contain numbers only."
        }
        if (pin.length < MIN_DIGITS) {
            return "PIN must be at least $MIN_DIGITS digits."
        }
        if (pin.length > MAX_DIGITS) {
            return "PIN cannot exceed $MAX_DIGITS digits."
        }
        return null
    }

    fun getConfirmPinError(pin: String, confirmPin: String): String? {
        if (confirmPin.isEmpty()) {
            return "Please confirm your PIN."
        }
        if (pin != confirmPin) {
            return "PINs do not match. Please try again."
        }
        return null
    }
}

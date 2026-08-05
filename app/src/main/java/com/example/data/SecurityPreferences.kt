package com.example.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Manages persistent storage for onboarding state and security metadata.
 */
class SecurityPreferences(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isOnboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    var recoveryEmail: String
        get() = prefs.getString(KEY_RECOVERY_EMAIL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_RECOVERY_EMAIL, value).apply()

    var pinSalt: String
        get() = prefs.getString(KEY_PIN_SALT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PIN_SALT, value).apply()

    var pinHash: String
        get() = prefs.getString(KEY_PIN_HASH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PIN_HASH, value).apply()

    var totpSecret: String
        get() = prefs.getString(KEY_TOTP_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOTP_SECRET, value).apply()

    var isTotpVerified: Boolean
        get() = prefs.getBoolean(KEY_TOTP_VERIFIED, false)
        set(value) = prefs.edit().putBoolean(KEY_TOTP_VERIFIED, value).apply()

    fun saveRecoveryCodes(codes: List<String>) {
        val set = codes.toSet()
        prefs.edit().putStringSet(KEY_RECOVERY_CODES, set).apply()
    }

    fun getRecoveryCodes(): List<String> {
        val set = prefs.getStringSet(KEY_RECOVERY_CODES, emptySet()) ?: emptySet()
        return set.toList()
    }

    /**
     * Resets all onboarding state to allow re-testing or re-configuring setup.
     */
    fun resetAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "android_helper_security_prefs"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_RECOVERY_EMAIL = "recovery_email"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_TOTP_SECRET = "totp_secret"
        private const val KEY_TOTP_VERIFIED = "totp_verified"
        private const val KEY_RECOVERY_CODES = "recovery_codes"
    }
}

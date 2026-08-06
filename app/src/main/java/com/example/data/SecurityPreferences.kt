package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.security.KeystoreHelper

/**
 * Manages encrypted persistent storage for onboarding state and security metadata using Android Keystore.
 */
class SecurityPreferences(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isOnboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    var recoveryEmail: String
        get() = KeystoreHelper.decrypt(prefs.getString(KEY_RECOVERY_EMAIL_ENC, "") ?: "")
        set(value) {
            val encrypted = KeystoreHelper.encrypt(value)
            prefs.edit().putString(KEY_RECOVERY_EMAIL_ENC, encrypted).apply()
        }

    var pinSalt: String
        get() = KeystoreHelper.decrypt(prefs.getString(KEY_PIN_SALT_ENC, "") ?: "")
        set(value) {
            val encrypted = KeystoreHelper.encrypt(value)
            prefs.edit().putString(KEY_PIN_SALT_ENC, encrypted).apply()
        }

    var pinHash: String
        get() = KeystoreHelper.decrypt(prefs.getString(KEY_PIN_HASH_ENC, "") ?: "")
        set(value) {
            val encrypted = KeystoreHelper.encrypt(value)
            prefs.edit().putString(KEY_PIN_HASH_ENC, encrypted).apply()
        }

    var totpSecret: String
        get() = KeystoreHelper.decrypt(prefs.getString(KEY_TOTP_SECRET_ENC, "") ?: "")
        set(value) {
            val encrypted = KeystoreHelper.encrypt(value)
            prefs.edit().putString(KEY_TOTP_SECRET_ENC, encrypted).apply()
        }

    var isTotpVerified: Boolean
        get() = prefs.getBoolean(KEY_TOTP_VERIFIED, false)
        set(value) = prefs.edit().putBoolean(KEY_TOTP_VERIFIED, value).apply()

    var lastFailedAttemptTimestamp: Long
        get() = prefs.getLong(KEY_LAST_FAILED_ATTEMPT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_FAILED_ATTEMPT, value).apply()

    fun isLockedOut(): Boolean {
        val lastFailed = lastFailedAttemptTimestamp
        if (lastFailed == 0L) return false
        val elapsed = System.currentTimeMillis() - lastFailed
        return elapsed in 0 until LOCKOUT_DURATION_MS
    }

    fun saveRecoveryCodes(codes: List<String>) {
        val joined = codes.joinToString(",")
        val encrypted = KeystoreHelper.encrypt(joined)
        prefs.edit().putString(KEY_RECOVERY_CODES_ENC, encrypted).apply()
    }

    fun getRecoveryCodes(): List<String> {
        val encrypted = prefs.getString(KEY_RECOVERY_CODES_ENC, "") ?: ""
        val decrypted = KeystoreHelper.decrypt(encrypted)
        if (decrypted.isEmpty()) return emptyList()
        return decrypted.split(",")
    }

    var autoLockTimeoutSeconds: Int
        get() = prefs.getInt(KEY_AUTO_LOCK_TIMEOUT, 60)
        set(value) = prefs.edit().putInt(KEY_AUTO_LOCK_TIMEOUT, value).apply()

    var sessionTimeoutSeconds: Int
        get() = prefs.getInt(KEY_SESSION_TIMEOUT, 300)
        set(value) = prefs.edit().putInt(KEY_SESSION_TIMEOUT, value).apply()

    var clipboardClearTimeoutSeconds: Int
        get() = prefs.getInt(KEY_CLIPBOARD_CLEAR_TIMEOUT, 30)
        set(value) = prefs.edit().putInt(KEY_CLIPBOARD_CLEAR_TIMEOUT, value).apply()

    var appTheme: String
        get() = prefs.getString(KEY_APP_THEME, "SYSTEM") ?: "SYSTEM"
        set(value) = prefs.edit().putString(KEY_APP_THEME, value).apply()

    var gridSize: Int
        get() = prefs.getInt(KEY_GRID_SIZE, 2)
        set(value) = prefs.edit().putInt(KEY_GRID_SIZE, value).apply()

    var requirePinForSensitive: Boolean
        get() = prefs.getBoolean(KEY_REQUIRE_PIN_FOR_SENSITIVE, true)
        set(value) = prefs.edit().putBoolean(KEY_REQUIRE_PIN_FOR_SENSITIVE, value).apply()

    var recentSearchesJson: String
        get() {
            val encrypted = prefs.getString(KEY_RECENT_SEARCHES_JSON, "") ?: ""
            if (encrypted.isEmpty()) return "[]"
            return KeystoreHelper.decrypt(encrypted)
        }
        set(value) {
            val encrypted = KeystoreHelper.encrypt(value)
            prefs.edit().putString(KEY_RECENT_SEARCHES_JSON, encrypted).apply()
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
        private const val KEY_RECOVERY_EMAIL_ENC = "recovery_email_enc"
        private const val KEY_PIN_SALT_ENC = "pin_salt_enc"
        private const val KEY_PIN_HASH_ENC = "pin_hash_enc"
        private const val KEY_TOTP_SECRET_ENC = "totp_secret_enc"
        private const val KEY_TOTP_VERIFIED = "totp_verified"
        private const val KEY_RECOVERY_CODES_ENC = "recovery_codes_enc"
        private const val KEY_LAST_FAILED_ATTEMPT = "last_failed_attempt"
        private const val KEY_AUTO_LOCK_TIMEOUT = "auto_lock_timeout"
        private const val KEY_SESSION_TIMEOUT = "session_timeout"
        private const val KEY_CLIPBOARD_CLEAR_TIMEOUT = "clipboard_clear_timeout"
        private const val KEY_APP_THEME = "app_theme"
        private const val KEY_GRID_SIZE = "grid_size"
        private const val KEY_REQUIRE_PIN_FOR_SENSITIVE = "require_pin_for_sensitive"
        private const val KEY_RECENT_SEARCHES_JSON = "recent_searches_json"
        const val LOCKOUT_DURATION_MS = 30_000L
    }
}

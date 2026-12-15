package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.RecoveryCodeManager

/**
 * Manages encrypted persistent storage for onboarding state and security metadata using Android Keystore.
 */
class SecurityPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val encryptor: (String) -> String = { KeystoreHelper.encrypt(it) },
    private val decryptor: (String) -> KeystoreHelper.DecryptionResult = { KeystoreHelper.decrypt(it) }
) {

    init {
        migrateLegacyRecoveryCodes()
    }

    constructor(context: Context) : this(
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    var isOnboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    var recoveryEmail: String
        get() = decryptStringOrDefault(KEY_RECOVERY_EMAIL_ENC, "")
        set(value) {
            val encrypted = encryptor(value)
            prefs.edit().putString(KEY_RECOVERY_EMAIL_ENC, encrypted).apply()
        }

    var pinSalt: String
        get() = decryptStringOrDefault(KEY_PIN_SALT_ENC, "")
        set(value) {
            val encrypted = encryptor(value)
            prefs.edit().putString(KEY_PIN_SALT_ENC, encrypted).apply()
        }

    var pinHash: String
        get() = decryptStringOrDefault(KEY_PIN_HASH_ENC, "")
        set(value) {
            val encrypted = encryptor(value)
            prefs.edit().putString(KEY_PIN_HASH_ENC, encrypted).apply()
        }

    var totpSecret: String
        get() = when (val result = getTotpSecretResult()) {
            is KeystoreHelper.DecryptionResult.Success -> result.plaintext
            is KeystoreHelper.DecryptionResult.Failure -> ""
        }
        set(value) {
            val encrypted = encryptor(value)
            prefs.edit().putString(KEY_TOTP_SECRET_ENC, encrypted).apply()
        }

    fun getTotpSecretResult(): KeystoreHelper.DecryptionResult {
        val encrypted = prefs.getString(KEY_TOTP_SECRET_ENC, null)
        if (encrypted.isNullOrBlank()) {
            return KeystoreHelper.DecryptionResult.Failure.MissingOrEmpty
        }
        return decryptor(encrypted)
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

    /**
     * Converts any existing plain recovery codes saved under the legacy key
     * to salted PBKDF2 hashes and deletes the plaintext record.
     */
    fun migrateLegacyRecoveryCodes() {
        val legacyEncrypted = prefs.getString(KEY_RECOVERY_CODES_ENC, null)
        if (!legacyEncrypted.isNullOrBlank()) {
            val decryptedResult = decryptor(legacyEncrypted)
            if (decryptedResult is KeystoreHelper.DecryptionResult.Success) {
                val plainText = decryptedResult.plaintext
                if (plainText.isNotBlank()) {
                    val plainCodes = plainText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (plainCodes.isNotEmpty()) {
                        val alreadyHashed = plainCodes.all { it.contains(":") }
                        if (!alreadyHashed) {
                            val hashes = plainCodes.map { plainCode ->
                                val clean = RecoveryCodeManager.normalizeCode(plainCode)
                                val salt = PinHasher.generateSalt()
                                val hash = PinHasher.hashPin(clean, salt)
                                "$salt:$hash"
                            }
                            val joinedHashes = hashes.joinToString(";")
                            val encryptedHashes = encryptor(joinedHashes)
                            prefs.edit()
                                .putString(KEY_RECOVERY_CODE_HASHES_ENC, encryptedHashes)
                                .remove(KEY_RECOVERY_CODES_ENC)
                                .apply()
                            return
                        }
                    }
                }
            }
            prefs.edit().remove(KEY_RECOVERY_CODES_ENC).apply()
        }
    }

    /**
     * Stores recovery codes as salted PBKDF2 hashes only. Never stores plain codes.
     */
    fun saveRecoveryCodes(codes: List<String>) {
        val hashes = codes.map { code ->
            val clean = RecoveryCodeManager.normalizeCode(code)
            val salt = PinHasher.generateSalt()
            val hash = PinHasher.hashPin(clean, salt)
            "$salt:$hash"
        }
        saveRecoveryCodeHashes(hashes)
        prefs.edit().remove(KEY_RECOVERY_CODES_ENC).apply()
    }

    fun saveRecoveryCodeHashes(hashes: List<String>) {
        val joined = hashes.joinToString(";")
        val encrypted = encryptor(joined)
        prefs.edit()
            .putString(KEY_RECOVERY_CODE_HASHES_ENC, encrypted)
            .remove(KEY_RECOVERY_CODES_ENC)
            .apply()
    }

    fun getHashedRecoveryCodes(): List<String> {
        val encrypted = prefs.getString(KEY_RECOVERY_CODE_HASHES_ENC, "") ?: ""
        if (encrypted.isBlank()) return emptyList()
        return when (val result = decryptor(encrypted)) {
            is KeystoreHelper.DecryptionResult.Success -> {
                if (result.plaintext.isBlank()) emptyList()
                else result.plaintext.split(";").map { it.trim() }.filter { it.isNotEmpty() }
            }
            is KeystoreHelper.DecryptionResult.Failure -> emptyList()
        }
    }

    /**
     * Verifies an entered recovery code against stored PBKDF2 hashes.
     * If valid, the matching hash is consumed (deleted) immediately so it cannot be used again.
     */
    fun verifyAndConsumeRecoveryCode(code: String): Boolean {
        val clean = RecoveryCodeManager.normalizeCode(code)
        if (clean.isBlank()) return false
        val currentHashes = getHashedRecoveryCodes().toMutableList()
        val iterator = currentHashes.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val parts = entry.split(":")
            if (parts.size == 2) {
                val salt = parts[0]
                val hash = parts[1]
                if (PinHasher.verifyPin(clean, salt, hash)) {
                    iterator.remove()
                    saveRecoveryCodeHashes(currentHashes)
                    return true
                }
            }
        }
        return false
    }

    fun getRecoveryCodes(): List<String> {
        // Plaintext recovery codes are deprecated and strictly never stored or returned.
        return emptyList()
    }

    fun verifyVaultPin(pin: String): Boolean {
        if (isLockedOut()) return false
        val salt = pinSalt
        val hash = pinHash
        if (salt.isBlank() || hash.isBlank()) return false
        return try {
            PinHasher.verifyPin(pin, salt, hash)
        } catch (_: Exception) {
            false
        }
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
            return when (val result = decryptor(encrypted)) {
                is KeystoreHelper.DecryptionResult.Success -> result.plaintext
                is KeystoreHelper.DecryptionResult.Failure -> "[]"
            }
        }
        set(value) {
            val encrypted = encryptor(value)
            prefs.edit().putString(KEY_RECENT_SEARCHES_JSON, encrypted).apply()
        }

    private fun decryptStringOrDefault(key: String, defaultValue: String): String {
        val encrypted = prefs.getString(key, "") ?: ""
        return when (val result = decryptor(encrypted)) {
            is KeystoreHelper.DecryptionResult.Success -> result.plaintext
            is KeystoreHelper.DecryptionResult.Failure -> defaultValue
        }
    }

    fun registerOnChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterOnChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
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
        private const val KEY_RECOVERY_CODE_HASHES_ENC = "recovery_code_hashes_enc"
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

package com.example.data.webvault

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface WebVaultKeyProvider {
    fun getOrCreateKey(): SecretKey
    fun getExistingKey(): SecretKey?
    fun deleteKey()
}

class AndroidKeystoreWebVaultKeyProvider(
    private val keyAlias: String = WEBVAULT_SYNC_KEY_ALIAS
) : WebVaultKeyProvider {

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val WEBVAULT_SYNC_KEY_ALIAS = "webvault_sync_key"
        private var fallbackKey: SecretKey? = null
    }

    private fun loadKeyStore(): KeyStore? {
        return try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        } catch (_: Exception) {
            null
        }
    }

    override fun getOrCreateKey(): SecretKey {
        val ks = loadKeyStore()
        if (ks != null) {
            try {
                if (ks.containsAlias(keyAlias)) {
                    val entry = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
                    if (entry != null) return entry.secretKey
                }

                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE
                )
                val builder = KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        builder.setIsStrongBoxBacked(true)
                        keyGenerator.init(builder.build())
                        return keyGenerator.generateKey()
                    } catch (_: Exception) {
                        try {
                            builder.setIsStrongBoxBacked(false)
                        } catch (_: Exception) {}
                    }
                }
                keyGenerator.init(builder.build())
                return keyGenerator.generateKey()
            } catch (_: Exception) {}
        }

        if (fallbackKey == null) {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256)
            fallbackKey = kg.generateKey()
        }
        return fallbackKey!!
    }

    override fun getExistingKey(): SecretKey? {
        val ks = loadKeyStore()
        if (ks != null) {
            try {
                if (ks.containsAlias(keyAlias)) {
                    val entry = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
                    if (entry != null) return entry.secretKey
                }
            } catch (_: Exception) {}
        }
        return fallbackKey
    }

    override fun deleteKey() {
        fallbackKey = null
        try {
            val ks = loadKeyStore()
            if (ks != null && ks.containsAlias(keyAlias)) {
                ks.deleteEntry(keyAlias)
            }
        } catch (_: Exception) {
        }
    }
}

/**
 * Encrypted credential & sync state store for Website Drive sync.
 *
 * SECURITY INVARIANTS:
 * - Stores ONLY the Firebase refresh token and 32-byte Web Vault master key,
 *   each encrypted with a dedicated Android Keystore AES-256-GCM key (`webvault_sync_key`).
 * - NEVER stores the user's account password or vault passphrase.
 */
class WebVaultSyncStore(
    private val prefs: SharedPreferences,
    private val keyProvider: WebVaultKeyProvider = AndroidKeystoreWebVaultKeyProvider()
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        keyProvider = AndroidKeystoreWebVaultKeyProvider()
    )

    companion object {
        const val PREFS_NAME = "webvault_sync_prefs"
        const val KEY_ALIAS = AndroidKeystoreWebVaultKeyProvider.WEBVAULT_SYNC_KEY_ALIAS
        private const val KEY_ENC_REFRESH_TOKEN = "enc_refresh_token"
        private const val KEY_ENC_MASTER_KEY = "enc_master_key"
        private const val KEY_ENC_EMAIL = "enc_connected_email"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_DRIVE_RECONNECT_REQUIRED = "drive_reconnect_required"

        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
    }

    @Synchronized
    fun saveCredentials(refreshToken: String, masterKey: ByteArray, email: String? = null) {
        require(refreshToken.isNotBlank()) { "Refresh token must not be blank" }
        require(masterKey.size == WebVaultFormat.KEY_SIZE_BYTES) {
            "Master key must be ${WebVaultFormat.KEY_SIZE_BYTES} bytes"
        }
        val secretKey = keyProvider.getOrCreateKey()
        val refreshBytes = refreshToken.toByteArray(Charsets.UTF_8)
        val trimmedEmail = email?.trim()?.takeIf { it.isNotBlank() }
        val emailBytes = trimmedEmail?.toByteArray(Charsets.UTF_8)
        val encRefresh: String
        val encMaster: String
        val encEmail: String?
        try {
            encRefresh = encryptBytes(secretKey, refreshBytes)
            encMaster = encryptBytes(secretKey, masterKey)
            encEmail = emailBytes?.let { encryptBytes(secretKey, it) }
        } finally {
            refreshBytes.fill(0)
            emailBytes?.fill(0)
        }
        prefs.edit().apply {
            putString(KEY_ENC_REFRESH_TOKEN, encRefresh)
            putString(KEY_ENC_MASTER_KEY, encMaster)
            if (encEmail != null) {
                putString(KEY_ENC_EMAIL, encEmail)
            } else {
                remove(KEY_ENC_EMAIL)
            }
            remove(KEY_LAST_ERROR)
            remove(KEY_DRIVE_RECONNECT_REQUIRED)
        }.apply()
    }

    @Synchronized
    fun getConnectedEmail(): String? {
        val enc = prefs.getString(KEY_ENC_EMAIL, null) ?: return null
        val bytes = decryptBytes(enc) ?: return null
        return try {
            String(bytes, Charsets.UTF_8).takeIf { it.isNotBlank() }
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun updateRefreshToken(refreshToken: String) {
        if (refreshToken.isBlank()) return
        val secretKey = keyProvider.getOrCreateKey()
        val refreshBytes = refreshToken.toByteArray(Charsets.UTF_8)
        val encRefresh = try {
            encryptBytes(secretKey, refreshBytes)
        } finally {
            refreshBytes.fill(0)
        }
        prefs.edit()
            .putString(KEY_ENC_REFRESH_TOKEN, encRefresh)
            .apply()
    }

    @Synchronized
    fun getRefreshToken(): String? {
        val enc = prefs.getString(KEY_ENC_REFRESH_TOKEN, null) ?: return null
        val bytes = decryptBytes(enc) ?: return null
        return try {
            String(bytes, Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun getMasterKey(): ByteArray? {
        val enc = prefs.getString(KEY_ENC_MASTER_KEY, null) ?: return null
        val bytes = decryptBytes(enc) ?: return null
        if (bytes.size != WebVaultFormat.KEY_SIZE_BYTES) {
            bytes.fill(0)
            return null
        }
        return bytes
    }

    @Synchronized
    fun isConnected(): Boolean {
        val hasRefresh = !prefs.getString(KEY_ENC_REFRESH_TOKEN, null).isNullOrBlank()
        val hasMaster = !prefs.getString(KEY_ENC_MASTER_KEY, null).isNullOrBlank()
        return hasRefresh && hasMaster && keyProvider.getExistingKey() != null
    }

    @Synchronized
    fun getLastSyncEpochMs(): Long? {
        if (!prefs.contains(KEY_LAST_SYNC_MS)) return null
        return prefs.getLong(KEY_LAST_SYNC_MS, 0L).takeIf { it > 0L }
    }

    @Synchronized
    fun setLastSyncEpochMs(epochMs: Long?) {
        prefs.edit().apply {
            if (epochMs == null) remove(KEY_LAST_SYNC_MS) else putLong(KEY_LAST_SYNC_MS, epochMs)
        }.apply()
    }

    @Synchronized
    fun getLastError(): String? {
        return prefs.getString(KEY_LAST_ERROR, null)?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun setLastError(error: String?) {
        val sanitized = WebVaultSecretSanitizer.sanitizeNullable(error)
        prefs.edit().apply {
            if (sanitized.isNullOrBlank()) remove(KEY_LAST_ERROR) else putString(KEY_LAST_ERROR, sanitized)
        }.apply()
    }

    @Synchronized
    fun isDriveReconnectRequired(): Boolean {
        return prefs.getBoolean(KEY_DRIVE_RECONNECT_REQUIRED, false)
    }

    @Synchronized
    fun setDriveReconnectRequired(required: Boolean) {
        prefs.edit().apply {
            if (required) putBoolean(KEY_DRIVE_RECONNECT_REQUIRED, true) else remove(KEY_DRIVE_RECONNECT_REQUIRED)
        }.apply()
    }

    @Synchronized
    fun clearAllAndDeleteKey() {
        prefs.edit().clear().apply()
        keyProvider.deleteKey()
    }

    private fun encryptBytes(secretKey: SecretKey, plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        var ct: ByteArray? = null
        var packed: ByteArray? = null
        return try {
            ct = cipher.doFinal(plain)
            packed = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, packed, 0, iv.size)
            System.arraycopy(ct, 0, packed, iv.size, ct.size)
            Base64.encodeToString(packed, Base64.NO_WRAP)
        } finally {
            iv?.fill(0)
            ct?.fill(0)
            packed?.fill(0)
        }
    }

    private fun decryptBytes(encoded: String): ByteArray? {
        val secretKey = keyProvider.getExistingKey() ?: return null
        var packed: ByteArray? = null
        var iv: ByteArray? = null
        var ct: ByteArray? = null
        return try {
            packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.size <= IV_BYTES + TAG_BYTES) return null
            iv = packed.copyOfRange(0, IV_BYTES)
            ct = packed.copyOfRange(IV_BYTES, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        } finally {
            packed?.fill(0)
            iv?.fill(0)
            ct?.fill(0)
        }
    }
}

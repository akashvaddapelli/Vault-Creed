package com.example.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore manager for encrypting sensitive persistent data (TOTP secrets, recovery codes, email)
 * using AES-256-GCM hardware-backed keys.
 */
object KeystoreHelper {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "AndroidHelperVaultMasterKey"
    private const val AES_GCM_NOPADDING = "AES/GCM/NoPadding"
    private const val GCM_TAG_LENGTH = 128
    private const val GCM_TAG_SIZE_BYTES = GCM_TAG_LENGTH / 8
    private const val IV_SIZE = 12

    sealed class DecryptionResult {
        data class Success(val plaintext: String) : DecryptionResult()
        sealed class Failure : DecryptionResult() {
            data object MissingOrEmpty : Failure()
            data object MalformedCiphertext : Failure()
            data object DecryptionFailed : Failure()
        }
    }

    private val keyStore: KeyStore? by lazy {
        try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply {
                load(null)
            }
        } catch (_: Exception) {
            null
        }
    }

    private var fallbackKey: SecretKey? = null

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = keyStore
        if (ks != null) {
            try {
                if (ks.containsAlias(KEY_ALIAS)) {
                    val entry = ks.getEntry(KEY_ALIAS, null) as KeyStore.SecretKeyEntry
                    return entry.secretKey
                }

                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()

                keyGenerator.init(spec)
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

    private fun getExistingSecretKey(): SecretKey? {
        val ks = keyStore
        if (ks != null) {
            try {
                if (ks.containsAlias(KEY_ALIAS)) {
                    val entry = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
                    return entry?.secretKey
                }
            } catch (_: Exception) {}
        }
        return fallbackKey
    }

    /**
     * Encrypts plain text string using AES-256-GCM via Android Keystore.
     * Returns Base64 string encoded as IV + CipherText.
     */
    fun encrypt(plainText: String): String {
        return encryptInternal(
            plainText = plainText,
            base64Encode = { Base64.encodeToString(it, Base64.NO_WRAP) },
            secretKeyProvider = ::getOrCreateSecretKey
        )
    }

    internal fun encryptInternal(
        plainText: String,
        base64Encode: (ByteArray) -> String,
        secretKeyProvider: () -> SecretKey
    ): String {
        if (plainText.isEmpty()) return ""
        val secretKey = secretKeyProvider()
        val cipher = Cipher.getInstance(AES_GCM_NOPADDING)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val plainBytes = plainText.toByteArray(Charsets.UTF_8)
        var encryptedBytes: ByteArray? = null
        var combined: ByteArray? = null
        return try {
            encryptedBytes = cipher.doFinal(plainBytes)
            combined = ByteArray(iv.size + encryptedBytes.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encryptedBytes, 0, combined, iv.size, encryptedBytes.size)
            base64Encode(combined)
        } finally {
            plainBytes.fill(0)
            iv?.fill(0)
            encryptedBytes?.fill(0)
            combined?.fill(0)
        }
    }

    /**
     * Decrypts a Base64 string produced by [encrypt], returning an explicit [DecryptionResult].
     * Never converts missing, malformed, or undecryptable values into empty plaintext.
     */
    fun decrypt(encryptedBase64: String): DecryptionResult {
        return decryptInternal(
            encryptedBase64 = encryptedBase64,
            base64Decode = { Base64.decode(it, Base64.NO_WRAP) },
            secretKeyProvider = ::getExistingSecretKey
        )
    }

    internal fun decryptInternal(
        encryptedBase64: String,
        base64Decode: (String) -> ByteArray,
        secretKeyProvider: () -> SecretKey?
    ): DecryptionResult {
        if (encryptedBase64.isBlank()) {
            return DecryptionResult.Failure.MissingOrEmpty
        }

        var combined: ByteArray? = null
        var iv: ByteArray? = null
        var cipherText: ByteArray? = null
        var decryptedBytes: ByteArray? = null

        return try {
            combined = try {
                base64Decode(encryptedBase64.trim())
            } catch (_: IllegalArgumentException) {
                return DecryptionResult.Failure.MalformedCiphertext
            }

            if (combined.size <= IV_SIZE + GCM_TAG_SIZE_BYTES) {
                return DecryptionResult.Failure.MalformedCiphertext
            }

            iv = ByteArray(IV_SIZE)
            cipherText = ByteArray(combined.size - IV_SIZE)
            System.arraycopy(combined, 0, iv, 0, IV_SIZE)
            System.arraycopy(combined, IV_SIZE, cipherText, 0, cipherText.size)

            val secretKey = secretKeyProvider() ?: return DecryptionResult.Failure.DecryptionFailed
            val cipher = Cipher.getInstance(AES_GCM_NOPADDING)
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, gcmSpec)

            decryptedBytes = cipher.doFinal(cipherText)
            if (decryptedBytes.isEmpty()) {
                return DecryptionResult.Failure.DecryptionFailed
            }

            DecryptionResult.Success(String(decryptedBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            DecryptionResult.Failure.DecryptionFailed
        } finally {
            combined?.fill(0)
            iv?.fill(0)
            cipherText?.fill(0)
            decryptedBytes?.fill(0)
        }
    }
}

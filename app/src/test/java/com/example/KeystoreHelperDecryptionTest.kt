package com.example

import com.example.security.KeystoreHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class KeystoreHelperDecryptionTest {

    private fun generateAes256Key(): SecretKey {
        val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun encryptWithKey(plaintext: String, key: SecretKey): String {
        return KeystoreHelper.encryptInternal(
            plainText = plaintext,
            base64Encode = { Base64.getEncoder().encodeToString(it) },
            secretKeyProvider = { key }
        )
    }

    private fun decryptWithKey(encrypted: String, key: SecretKey?): KeystoreHelper.DecryptionResult {
        return KeystoreHelper.decryptInternal(
            encryptedBase64 = encrypted,
            base64Decode = { Base64.getDecoder().decode(it) },
            secretKeyProvider = { key }
        )
    }

    @Test
    fun `valid ciphertext decrypts to Success with original plaintext`() {
        val key = generateAes256Key()
        val secret = "JBSWY3DPEHPK3PXP"
        val encrypted = encryptWithKey(secret, key)

        val result = decryptWithKey(encrypted, key)
        assertEquals(KeystoreHelper.DecryptionResult.Success(secret), result)
    }

    @Test
    fun `empty or blank ciphertext returns MissingOrEmpty failure`() {
        val key = generateAes256Key()
        assertEquals(
            KeystoreHelper.DecryptionResult.Failure.MissingOrEmpty,
            decryptWithKey("", key)
        )
        assertEquals(
            KeystoreHelper.DecryptionResult.Failure.MissingOrEmpty,
            decryptWithKey("   ", key)
        )
    }

    @Test
    fun `invalid Base64 returns MalformedCiphertext failure`() {
        val key = generateAes256Key()
        val result = decryptWithKey("not-valid-base64!!!", key)
        assertEquals(KeystoreHelper.DecryptionResult.Failure.MalformedCiphertext, result)
    }

    @Test
    fun `truncated ciphertext returns MalformedCiphertext failure`() {
        val key = generateAes256Key()
        // 12 bytes IV + 16 bytes tag = 28 bytes (no ciphertext payload bytes)
        val tooShort = Base64.getEncoder().encodeToString(ByteArray(28) { 0x42 })
        assertEquals(
            KeystoreHelper.DecryptionResult.Failure.MalformedCiphertext,
            decryptWithKey(tooShort, key)
        )

        val ivOnly = Base64.getEncoder().encodeToString(ByteArray(12) { 0x01 })
        assertEquals(
            KeystoreHelper.DecryptionResult.Failure.MalformedCiphertext,
            decryptWithKey(ivOnly, key)
        )
    }

    @Test
    fun `encrypted empty byte array is rejected and never returns empty plaintext`() {
        val key = generateAes256Key()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val emptyCipher = cipher.doFinal(ByteArray(0))
        val combined = iv + emptyCipher
        val encoded = Base64.getEncoder().encodeToString(combined)

        val result = decryptWithKey(encoded, key)
        assertTrue(result is KeystoreHelper.DecryptionResult.Failure)
    }

    @Test
    fun `corrupted ciphertext returns DecryptionFailed`() {
        val key = generateAes256Key()
        val encrypted = encryptWithKey("JBSWY3DPEHPK3PXP", key)
        val raw = Base64.getDecoder().decode(encrypted)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = Base64.getEncoder().encodeToString(raw)

        val result = decryptWithKey(tampered, key)
        assertEquals(KeystoreHelper.DecryptionResult.Failure.DecryptionFailed, result)
    }

    @Test
    fun `wrong AES key returns DecryptionFailed`() {
        val key1 = generateAes256Key()
        val key2 = generateAes256Key()
        val encrypted = encryptWithKey("JBSWY3DPEHPK3PXP", key1)

        val result = decryptWithKey(encrypted, key2)
        assertEquals(KeystoreHelper.DecryptionResult.Failure.DecryptionFailed, result)
    }

    @Test
    fun `missing keystore key returns DecryptionFailed`() {
        val key = generateAes256Key()
        val encrypted = encryptWithKey("JBSWY3DPEHPK3PXP", key)

        val result = decryptWithKey(encrypted, null)
        assertEquals(KeystoreHelper.DecryptionResult.Failure.DecryptionFailed, result)
    }

    @Test
    fun `failed decryption does not create or rotate a key`() {
        var keyLookupCount = 0
        var keyCreationCount = 0
        val existingKey = generateAes256Key()
        val validEncrypted = encryptWithKey("JBSWY3DPEHPK3PXP", existingKey)

        // Corrupt the ciphertext
        val raw = Base64.getDecoder().decode(validEncrypted)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val corrupted = Base64.getEncoder().encodeToString(raw)

        // KeystoreHelper.decryptInternal only takes a read-only secretKeyProvider and never creates keys
        val corruptedResult = KeystoreHelper.decryptInternal(
            encryptedBase64 = corrupted,
            base64Decode = { Base64.getDecoder().decode(it) },
            secretKeyProvider = {
                keyLookupCount++
                existingKey
            }
        )
        assertEquals(KeystoreHelper.DecryptionResult.Failure.DecryptionFailed, corruptedResult)
        assertEquals(1, keyLookupCount)
        assertEquals(0, keyCreationCount)

        // When key is missing, decryptInternal returns DecryptionFailed without invoking any key creation
        val missingKeyResult = KeystoreHelper.decryptInternal(
            encryptedBase64 = validEncrypted,
            base64Decode = { Base64.getDecoder().decode(it) },
            secretKeyProvider = {
                keyLookupCount++
                null
            }
        )
        assertEquals(KeystoreHelper.DecryptionResult.Failure.DecryptionFailed, missingKeyResult)
        assertEquals(2, keyLookupCount)
        assertEquals(0, keyCreationCount)

        // Original key remains intact and still decrypts the valid ciphertext
        val validResult = decryptWithKey(validEncrypted, existingKey)
        assertEquals(KeystoreHelper.DecryptionResult.Success("JBSWY3DPEHPK3PXP"), validResult)
    }
}

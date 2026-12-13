package com.example.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Provides secure key stretching and hashing for Vault PINs using PBKDF2-HMAC-SHA256 with random 128-bit salt
 * and 100,000 iterations (NIST / OWASP recommended standard).
 *
 * PBKDF2WithHmacSHA256 is natively supported in Android JCE without external C/native libraries,
 * making it ideal for mobile security, key stretching, and protection against GPU/ASIC brute-force attacks.
 */
object PinHasher {

    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTE_SIZE = 16

    /**
     * Generates a random 16-byte (128-bit) salt as a Hex string using [SecureRandom].
     */
    fun generateSalt(): String {
        val random = SecureRandom()
        val saltBytes = ByteArray(SALT_BYTE_SIZE)
        random.nextBytes(saltBytes)
        return saltBytes.toHexString()
    }

    /**
     * Hashes the PIN using PBKDF2-HMAC-SHA256 with 100,000 iterations and 256-bit output.
     */
    fun hashPin(pinCharArrayList: CharArray, saltHex: String): String {
        val saltBytes = hexToByteArray(saltHex)
        val spec = PBEKeySpec(pinCharArrayList, saltBytes, ITERATIONS, KEY_LENGTH_BITS)
        return try {
            val skf = SecretKeyFactory.getInstance(ALGORITHM)
            val hashBytes = skf.generateSecret(spec).encoded
            hashBytes.toHexString()
        } finally {
            spec.clearPassword() // Clear PINCharArray from heap memory after use
            saltBytes.fill(0)
        }
    }

    /**
     * Helper overload for String PINs.
     */
    fun hashPin(pin: String, saltHex: String): String {
        val charArray = pin.toCharArray()
        return try {
            hashPin(charArray, saltHex)
        } finally {
            charArray.fill('\u0000') // Zeroize PIN memory
        }
    }

    /**
     * Verifies if a user-entered PIN matches the stored salt and hash using constant-time comparison.
     */
    fun verifyPin(enteredPin: String, storedSaltHex: String, storedHashHex: String): Boolean {
        if (enteredPin.isEmpty() || storedSaltHex.isEmpty() || storedHashHex.isEmpty() || storedSaltHex.length % 2 != 0) {
            return false
        }
        return try {
            val computedHashHex = hashPin(enteredPin, storedSaltHex)
            constantTimeEquals(computedHashHex, storedHashHex)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Constant-time string comparison to prevent timing side-channel attacks.
     */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.toByteArray(Charsets.UTF_8)
        val bBytes = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(aBytes, bBytes)
    }

    private fun ByteArray.toHexString(): String {
        return joinToString("") { "%02x".format(it) }
    }

    private fun hexToByteArray(hex: String): ByteArray {
        val result = ByteArray(hex.length / 2)
        for (i in result.indices) {
            val index = i * 2
            val item = hex.substring(index, index + 2)
            result[i] = item.toInt(16).toByte()
        }
        return result
    }
}

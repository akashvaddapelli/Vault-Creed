package com.example.security

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Provides secure hashing for Vault PINs using SHA-256 with random salt.
 * Avoids storing plain text PINs.
 */
object PinHasher {

    /**
     * Generates a random 16-byte salt as a Hex string.
     */
    fun generateSalt(): String {
        val random = SecureRandom()
        val saltBytes = ByteArray(16)
        random.nextBytes(saltBytes)
        return saltBytes.toHexString()
    }

    /**
     * Hashes the PIN combined with the salt using SHA-256.
     */
    fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val combined = "$pin:$salt".toByteArray(Charsets.UTF_8)
        val hashBytes = digest.digest(combined)
        return hashBytes.toHexString()
    }

    /**
     * Verifies if a user-entered PIN matches the stored salt and hash.
     */
    fun verifyPin(enteredPin: String, storedSalt: String, storedHash: String): Boolean {
        val computedHash = hashPin(enteredPin, storedSalt)
        return computedHash.equals(storedHash, ignoreCase = true)
    }

    private fun ByteArray.toHexString(): String {
        return joinToString("") { "%02x".format(it) }
    }
}

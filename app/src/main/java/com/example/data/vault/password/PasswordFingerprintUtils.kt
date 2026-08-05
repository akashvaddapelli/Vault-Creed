package com.example.data.vault.password

import java.security.MessageDigest

/**
 * Utility for computing secure, salted fingerprints of passwords.
 *
 * Security Decisions:
 * - Computes a SHA-256 hash using a fixed internal vault salt.
 * - Allows duplicate detection across password vault items WITHOUT ever exposing plaintext passwords.
 * - Fingerprints are stored in metadata and compared strictly in memory or database queries.
 */
object PasswordFingerprintUtils {

    private const val FINGERPRINT_SALT = "VAULT_PASSWORD_FP_SALT_V1_KEY"

    fun computeFingerprint(passwordText: String): String {
        if (passwordText.isEmpty()) return ""
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val saltedBytes = (FINGERPRINT_SALT + ":" + passwordText).toByteArray(Charsets.UTF_8)
            val hashBytes = digest.digest(saltedBytes)
            hashBytes.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }
}

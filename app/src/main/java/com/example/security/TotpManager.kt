package com.example.security

import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Handles TOTP (Time-based One-Time Password) generation and verification according to RFC 6238.
 * Compatible with Microsoft Authenticator, Google Authenticator, Authy, etc.
 * Uses strict RFC 4648 Base32 validation and constant-time code verification to prevent timing side-channel attacks.
 */
object TotpManager {

    private const val BASE32_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val TIME_STEP_SECONDS = 30L
    private const val CODE_DIGITS = 6
    private const val CODE_MODULO = 1_000_000
    private const val MIN_SECRET_BYTES = 10 // 80 bits (16 Base32 characters)

    /**
     * Generates a random Base32 TOTP secret key (16 characters / 80 bits) using SecureRandom.
     */
    fun generateSecretKey(length: Int = 16): String {
        require(length >= 16) { "TOTP secret length must be at least 16 Base32 characters." }
        val random = SecureRandom()
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            val index = random.nextInt(BASE32_CHARS.length)
            sb.append(BASE32_CHARS[index])
        }
        return sb.toString()
    }

    /**
     * Generates a standard otpauth:// URL for QR code generation.
     */
    fun generateOtpAuthUri(
        accountName: String,
        secretKey: String,
        issuer: String = "Android Helper"
    ): String {
        val encodedAccount = URLEncoder.encode(accountName, "UTF-8").replace("+", "%20")
        val encodedIssuer = URLEncoder.encode(issuer, "UTF-8").replace("+", "%20")
        return "otpauth://totp/$encodedIssuer:$encodedAccount?secret=$secretKey&issuer=$encodedIssuer&algorithm=SHA1&digits=6&period=30"
    }

    /**
     * Returns true only when [secretKey] is non-empty, valid Base32, and decodes to at least [MIN_SECRET_BYTES].
     */
    fun isValidSecret(secretKey: String): Boolean {
        val decoded = decodeBase32Strict(secretKey) ?: return false
        decoded.fill(0)
        return true
    }

    /**
     * Calculates the TOTP code for a given valid Base32 secret key and timestamp (in seconds).
     * Throws [IllegalArgumentException] if the secret is empty, malformed, contains invalid Base32 characters,
     * or provides insufficient key material. Never falls back to "000000".
     */
    fun generateTotpCode(secretKey: String, timeSeconds: Long = System.currentTimeMillis() / 1000): String {
        require(timeSeconds >= 0L) { "Timestamp must be non-negative." }
        val keyBytes = decodeBase32Strict(secretKey)
            ?: throw IllegalArgumentException("Invalid or insufficient Base32 TOTP secret.")
        return try {
            generateTotpCodeFromKeyBytes(keyBytes, timeSeconds)
        } finally {
            keyBytes.fill(0)
        }
    }

    /**
     * Verifies user-entered 6-digit code against current, previous, and next 30-second windows using constant-time check.
     * Rejects invalid inputs and invalid Base32 secrets before reaching code comparison.
     */
    fun verifyCode(secretKey: String, userInputCode: String, timeSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
        if (timeSeconds < 0L) return false
        if (!isValidTotpCodeFormat(userInputCode)) {
            return false
        }

        val keyBytes = decodeBase32Strict(secretKey) ?: return false
        return try {
            var matchFound = false
            // Allow current window, -1 window (30s ago), and +1 window (30s ahead) for clock skew tolerance
            for (windowOffset in -1..1) {
                val checkTime = timeSeconds + (windowOffset * TIME_STEP_SECONDS)
                if (checkTime < 0L) continue
                val expectedCode = generateTotpCodeFromKeyBytes(keyBytes, checkTime)
                if (constantTimeEquals(expectedCode, userInputCode)) {
                    matchFound = true
                }
            }
            matchFound
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun isValidTotpCodeFormat(code: String): Boolean {
        return code.length == CODE_DIGITS && code.all { it in '0'..'9' }
    }

    private fun generateTotpCodeFromKeyBytes(keyBytes: ByteArray, timeSeconds: Long): String {
        val counter = timeSeconds / TIME_STEP_SECONDS
        val data = ByteBuffer.allocate(8).putLong(counter).array()
        var hash: ByteArray? = null
        return try {
            val mac = Mac.getInstance("HmacSHA1")
            val signKey = SecretKeySpec(keyBytes, "HmacSHA1")
            mac.init(signKey)
            hash = mac.doFinal(data)

            val offset = hash[hash.size - 1].toInt() and 0x0F
            val truncatedHash = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)

            val otp = truncatedHash % CODE_MODULO
            String.format(Locale.US, "%06d", otp)
        } finally {
            data.fill(0)
            hash?.fill(0)
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.toByteArray(Charsets.UTF_8)
        val bBytes = b.toByteArray(Charsets.UTF_8)
        return try {
            MessageDigest.isEqual(aBytes, bBytes)
        } finally {
            aBytes.fill(0)
            bBytes.fill(0)
        }
    }

    internal fun decodeBase32Strict(base32: String): ByteArray? {
        if (base32.isEmpty()) return null

        val upper = base32.uppercase(Locale.US)
        val firstPadIndex = upper.indexOf('=')
        val dataPart: String

        if (firstPadIndex >= 0) {
            dataPart = upper.substring(0, firstPadIndex)
            val padPart = upper.substring(firstPadIndex)
            if (!padPart.all { it == '=' }) return null
            val padCount = padPart.length
            if ((dataPart.length + padCount) % 8 != 0) return null
            val expectedPad = when (dataPart.length % 8) {
                0 -> 0
                2 -> 6
                4 -> 4
                5 -> 3
                7 -> 1
                else -> return null
            }
            if (padCount != expectedPad) return null
        } else {
            dataPart = upper
            if (dataPart.length % 8 in intArrayOf(1, 3, 6)) return null
        }

        if (dataPart.isEmpty()) return null

        val outputCapacity = (dataPart.length * 5) / 8
        if (outputCapacity < MIN_SECRET_BYTES) return null

        val result = ByteArray(outputCapacity)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0

        for (c in dataPart) {
            val valIndex = BASE32_CHARS.indexOf(c)
            if (valIndex < 0) {
                result.fill(0)
                return null
            }
            buffer = (buffer shl 5) or valIndex
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                result[outIndex++] = ((buffer shr bitsLeft) and 0xFF).toByte()
            }
        }

        if (bitsLeft > 0) {
            val trailingMask = (1 shl bitsLeft) - 1
            if ((buffer and trailingMask) != 0) {
                result.fill(0)
                return null
            }
        }

        if (outIndex < MIN_SECRET_BYTES) {
            result.fill(0)
            return null
        }

        return result
    }
}

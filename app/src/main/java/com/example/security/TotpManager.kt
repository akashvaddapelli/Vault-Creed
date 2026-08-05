package com.example.security

import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

/**
 * Handles TOTP (Time-based One-Time Password) generation and verification according to RFC 6238.
 * Compatible with Microsoft Authenticator, Google Authenticator, Authy, etc.
 * Uses constant-time code verification to prevent timing side-channel attacks.
 */
object TotpManager {

    private const val BASE32_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val TIME_STEP_SECONDS = 30L
    private const val CODE_DIGITS = 6

    /**
     * Generates a random Base32 TOTP secret key (16 characters / 80 bits) using SecureRandom.
     */
    fun generateSecretKey(length: Int = 16): String {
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
     * Calculates the TOTP code for a given secret key and timestamp (in seconds).
     */
    fun generateTotpCode(secretKey: String, timeSeconds: Long = System.currentTimeMillis() / 1000): String {
        val counter = timeSeconds / TIME_STEP_SECONDS
        val keyBytes = decodeBase32(secretKey)
        if (keyBytes.isEmpty()) return "000000"

        val data = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance("HmacSHA1")
        val signKey = SecretKeySpec(keyBytes, "HmacSHA1")
        mac.init(signKey)
        val hash = mac.doFinal(data)

        // Zeroize key bytes after HMAC initialization
        keyBytes.fill(0)

        val offset = (hash[hash.size - 1].toInt() and 0x0F)
        val truncatedHash = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)

        val otp = truncatedHash % 10.0.pow(CODE_DIGITS.toDouble()).toInt()
        return String.format("%06d", otp)
    }

    /**
     * Verifies user-entered 6-digit code against current, previous, and next 30-second windows using constant-time check.
     */
    fun verifyCode(secretKey: String, userInputCode: String, timeSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
        val cleanInput = userInputCode.trim().replace(" ", "").replace("-", "")
        if (cleanInput.length != CODE_DIGITS || !cleanInput.all { it.isDigit() }) {
            return false
        }

        var matchFound = false
        // Allow current window, -1 window (30s ago), and +1 window (30s ahead) for clock skew tolerance
        for (windowOffset in -1..1) {
            val checkTime = timeSeconds + (windowOffset * TIME_STEP_SECONDS)
            val expectedCode = generateTotpCode(secretKey, checkTime)
            if (constantTimeEquals(expectedCode, cleanInput)) {
                matchFound = true
            }
        }
        return matchFound
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.toByteArray(Charsets.UTF_8)
        val bBytes = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(aBytes, bBytes)
    }

    private fun decodeBase32(base32: String): ByteArray {
        val cleanInput = base32.trim().uppercase().replace("=", "").replace(" ", "")
        val bytes = mutableListOf<Byte>()
        var buffer = 0
        var bitsLeft = 0

        for (c in cleanInput) {
            val valIndex = BASE32_CHARS.indexOf(c)
            if (valIndex < 0) continue
            buffer = (buffer shl 5) or valIndex
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                bytes.add((buffer shr bitsLeft).toByte())
            }
        }
        return bytes.toByteArray()
    }
}

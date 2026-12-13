package com.example

import com.example.security.TotpManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpManagerTest {

    // RFC 6238 Appendix B SHA1 test secret: ASCII "12345678901234567890" (20 bytes)
    private val rfcSecret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
    // Standard 80-bit (10-byte / 16-char) Base32 secret matching generateSecretKey(16)
    private val valid80BitSecret = "JBSWY3DPEHPK3PXP"
    private val fixedTimeSeconds = 1_234_567_890L

    @Test
    fun `empty TOTP secret is rejected`() {
        assertFalse(TotpManager.isValidSecret(""))
        assertFalse(TotpManager.verifyCode("", "000000", fixedTimeSeconds))
        assertThrows(IllegalArgumentException::class.java) {
            TotpManager.generateTotpCode("", fixedTimeSeconds)
        }
    }

    @Test
    fun `whitespace-only TOTP secret is rejected`() {
        assertFalse(TotpManager.isValidSecret("   "))
        assertFalse(TotpManager.verifyCode("   ", "000000", fixedTimeSeconds))
        assertThrows(IllegalArgumentException::class.java) {
            TotpManager.generateTotpCode("   ", fixedTimeSeconds)
        }
    }

    @Test
    fun `invalid Base32 characters are rejected rather than skipped`() {
        val invalidSecrets = listOf(
            "JBSWY3DPEHPK3PX!",
            "0189018901890189",
            "JBSW Y3DP EHPK 3PXP",
            "JBSWY3DP-EHPK3PXP",
            "JBSWY3DPEHPK3PXP\n",
            "****************"
        )
        for (secret in invalidSecrets) {
            assertFalse("Expected invalid secret to be rejected", TotpManager.isValidSecret(secret))
            assertFalse("Expected 000000 bypass to be rejected", TotpManager.verifyCode(secret, "000000", fixedTimeSeconds))
            assertThrows(IllegalArgumentException::class.java) {
                TotpManager.generateTotpCode(secret, fixedTimeSeconds)
            }
        }
    }

    @Test
    fun `malformed or insufficient Base32 secret is rejected`() {
        val malformedSecrets = listOf(
            "JBSWY3DP",               // 8 chars = 5 bytes (< 10 byte minimum)
            "MFRGGZDF",               // 8 chars = 5 bytes (< 10 byte minimum)
            "JBSWY3DPEHPK3PXPA",      // 17 chars (length % 8 == 1, invalid RFC 4648)
            "JBSWY3DPEHPK3PXP=",      // invalid padding for 16-char (mod 8 == 0)
            "JBSWY3DPEHPK3PX======",  // wrong padding count
            "JBSWY3DP=HPK3PXP",       // non-trailing '='
            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJB" // 32 chars valid? Wait: 32 chars is valid, use 19 chars (mod 8 == 3)
        ).dropLast(1) + listOf(
            "JBSWY3DPEHPK3PXPABC",    // 19 chars (length % 8 == 3, invalid RFC 4648)
            "JBSWY3DPEHPK3PXPAB====",  // 18 data chars + 4 pad = 22 (not multiple of 8)
            "JBSWY3DPEHPK3PXPBQ======" // 18 data chars + 6 pad, but 'Q'=16 -> trailing 2 bits are 00, wait: 'B'=1 has non-zero trailing bits -> "JBSWY3DPEHPK3PXPAB======"
        ).dropLast(1) + listOf(
            "JBSWY3DPEHPK3PXPAB======" // 18 data chars + 6 pad = 24 chars, 'B' (1) has non-zero trailing 2 bits
        )

        for (secret in malformedSecrets) {
            assertFalse("Expected malformed secret to be rejected", TotpManager.isValidSecret(secret))
            assertFalse("Expected malformed secret to fail verification", TotpManager.verifyCode(secret, "000000", fixedTimeSeconds))
            assertThrows(IllegalArgumentException::class.java) {
                TotpManager.generateTotpCode(secret, fixedTimeSeconds)
            }
        }
    }

    @Test
    fun `valid RFC 6238 test vectors produce exact expected codes`() {
        // RFC 6238 Appendix B SHA1 8-digit vectors truncated to 6 digits
        assertEquals("287082", TotpManager.generateTotpCode(rfcSecret, 59L))
        assertEquals("081804", TotpManager.generateTotpCode(rfcSecret, 1_111_111_109L))
        assertEquals("005924", TotpManager.generateTotpCode(rfcSecret, 1_234_567_890L))
    }

    @Test
    fun `valid secret and valid current code is accepted`() {
        val currentCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds)
        assertTrue(TotpManager.verifyCode(valid80BitSecret, currentCode, fixedTimeSeconds))
        // Lowercase Base32 secret should also work per RFC 4648 case-insensitivity
        assertTrue(TotpManager.verifyCode(valid80BitSecret.lowercase(), currentCode, fixedTimeSeconds))
    }

    @Test
    fun `valid secret with RFC 4648 trailing padding is accepted`() {
        // 18 Base32 chars (18 % 8 == 2 -> 11 bytes) + 6 '=' padding chars = 24 chars
        // Last 5-bit group must have zero trailing 2 bits ('A' = 0)
        val paddedSecret = "JBSWY3DPEHPK3PXPAQ======"
        assertTrue(TotpManager.isValidSecret(paddedSecret))
        val code = TotpManager.generateTotpCode(paddedSecret, fixedTimeSeconds)
        assertTrue(TotpManager.verifyCode(paddedSecret, code, fixedTimeSeconds))
    }

    @Test
    fun `valid secret and incorrect code is rejected`() {
        val currentCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds)
        val wrongCode = if (currentCode == "123456") "654321" else "123456"
        assertFalse(TotpManager.verifyCode(valid80BitSecret, wrongCode, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, "000000", fixedTimeSeconds))
    }

    @Test
    fun `valid secret accepts previous and next 30-second windows and rejects further drift`() {
        val previousWindowCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds - 30L)
        val nextWindowCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds + 30L)
        val olderWindowCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds - 60L)
        val newerWindowCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds + 60L)

        assertTrue(TotpManager.verifyCode(valid80BitSecret, previousWindowCode, fixedTimeSeconds))
        assertTrue(TotpManager.verifyCode(valid80BitSecret, nextWindowCode, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, olderWindowCode, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, newerWindowCode, fixedTimeSeconds))
    }

    @Test
    fun `input shorter or longer than six digits is rejected`() {
        val validCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds)
        assertFalse(TotpManager.verifyCode(valid80BitSecret, "", fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, validCode.take(5), fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, validCode + "0", fixedTimeSeconds))
    }

    @Test
    fun `input containing non-digits is rejected`() {
        val validCode = TotpManager.generateTotpCode(valid80BitSecret, fixedTimeSeconds)
        val spaced = validCode.substring(0, 3) + " " + validCode.substring(3)
        val hyphenated = validCode.substring(0, 3) + "-" + validCode.substring(3)
        val withLetter = "a" + validCode.drop(1)
        val unicodeDigits = "١٢٣٤٥٦"

        assertFalse(TotpManager.verifyCode(valid80BitSecret, spaced, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, hyphenated, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, withLetter, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, unicodeDigits, fixedTimeSeconds))
        assertFalse(TotpManager.verifyCode(valid80BitSecret, "abcdef", fixedTimeSeconds))
    }

    @Test
    fun `generated secret keys are valid Base32 and work with verifyCode`() {
        val generated = TotpManager.generateSecretKey()
        assertEquals(16, generated.length)
        assertTrue(TotpManager.isValidSecret(generated))
        val code = TotpManager.generateTotpCode(generated, fixedTimeSeconds)
        assertTrue(TotpManager.verifyCode(generated, code, fixedTimeSeconds))
    }
}

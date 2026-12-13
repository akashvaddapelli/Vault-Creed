package com.example.security

import java.security.SecureRandom

/**
 * Generates and manages single-use recovery codes for Android Helper.
 */
object RecoveryCodeManager {

    private const val CHAR_POOL = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // Excludes ambiguous chars like I, O, 0, 1

    /**
     * Generates a list of [count] unique recovery codes in XXXX-XXXX-XXXX format.
     */
    fun generateRecoveryCodes(count: Int = 5): List<String> {
        val random = SecureRandom()
        val codes = mutableSetOf<String>()

        while (codes.size < count) {
            val part1 = randomBlock(random, 4)
            val part2 = randomBlock(random, 4)
            val part3 = randomBlock(random, 4)
            codes.add("$part1-$part2-$part3")
        }

        return codes.toList()
    }

    private fun randomBlock(random: SecureRandom, length: Int): String {
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            val idx = random.nextInt(CHAR_POOL.length)
            sb.append(CHAR_POOL[idx])
        }
        return sb.toString()
    }

    /**
     * Checks if the code matches the canonical XXXX-XXXX-XXXX format.
     */
    fun isValidFormat(code: String): Boolean {
        val trimmed = code.trim().uppercase()
        val regex = Regex("^[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}$")
        return regex.matches(trimmed)
    }

    /**
     * Normalizes a recovery code to uppercase canonical XXXX-XXXX-XXXX format,
     * handling optional hyphens and whitespace.
     */
    fun normalizeCode(code: String): String {
        val raw = code.trim().uppercase().replace(" ", "")
        if (isValidFormat(raw)) return raw
        val noHyphens = raw.replace("-", "")
        if (noHyphens.length == 12 && noHyphens.all { it in '0'..'9' || it in 'A'..'Z' }) {
            return "${noHyphens.substring(0, 4)}-${noHyphens.substring(4, 8)}-${noHyphens.substring(8, 12)}"
        }
        return raw
    }
}

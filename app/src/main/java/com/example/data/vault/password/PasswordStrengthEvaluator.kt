package com.example.data.vault.password

import java.util.Locale
import kotlin.math.log2

/**
 * Password Strength Evaluation Engine.
 * Evaluates password security locally without external network APIs based on:
 * - Length & Character set entropy
 * - Diversity of character pools (lowercase, uppercase, numbers, symbols)
 * - Pattern detection (sequences, repeated characters, common passwords)
 *
 * Security Considerations:
 * - Operates entirely offline in memory.
 * - Never logs or persists evaluated passwords.
 */
enum class PasswordStrengthLevel(val label: String, val score: Int) {
    VERY_WEAK("Very Weak", 10),
    WEAK("Weak", 35),
    MEDIUM("Medium", 60),
    STRONG("Strong", 85),
    VERY_STRONG("Very Strong", 100)
}

data class PasswordStrengthResult(
    val level: PasswordStrengthLevel,
    val score: Int, // 0 to 100
    val entropyBits: Double,
    val feedback: List<String>
)

object PasswordStrengthEvaluator {

    private val COMMON_PASSWORDS = setOf(
        "123456", "password", "123456789", "12345678", "12345", "1234567", "qwerty", "1234567890",
        "123123", "password1", "admin", "welcome", "letmein", "1234", "sunshine", "iloveyou",
        "princess", "charlie", "master", "football", "dragon", "monkey", "baseball", "shadow"
    )

    fun evaluate(password: String): PasswordStrengthResult {
        if (password.isEmpty()) {
            return PasswordStrengthResult(
                level = PasswordStrengthLevel.VERY_WEAK,
                score = 0,
                entropyBits = 0.0,
                feedback = listOf("Enter a password")
            )
        }

        val length = password.length
        var poolSize = 0
        var hasLower = false
        var hasUpper = false
        var hasNumber = false
        var hasSymbol = false

        password.forEach { ch ->
            when {
                ch.isLowerCase() -> hasLower = true
                ch.isUpperCase() -> hasUpper = true
                ch.isDigit() -> hasNumber = true
                else -> hasSymbol = true
            }
        }

        if (hasLower) poolSize += 26
        if (hasUpper) poolSize += 26
        if (hasNumber) poolSize += 10
        if (hasSymbol) poolSize += 32

        val entropyBits = if (poolSize > 0) length * log2(poolSize.toDouble()) else 0.0

        val feedback = mutableListOf<String>()

        if (length < 8) {
            feedback.add("Length should be at least 8 characters")
        }
        if (!hasUpper) feedback.add("Add uppercase letters (A-Z)")
        if (!hasLower) feedback.add("Add lowercase letters (a-z)")
        if (!hasNumber) feedback.add("Add numbers (0-9)")
        if (!hasSymbol) feedback.add("Add symbols (!@#$)")

        // Penalty checks
        var penalty = 0
        val lowerCasePwd = password.lowercase(Locale.ROOT)
        if (COMMON_PASSWORDS.any { lowerCasePwd.contains(it) }) {
            penalty += 40
            feedback.add("Avoid common dictionary words or patterns")
        }

        // Sequential characters penalty (e.g., "1234", "abcd")
        var seqCount = 0
        for (i in 0 until password.length - 1) {
            if (password[i + 1] - password[i] == 1) {
                seqCount++
            }
        }
        if (seqCount >= 3) {
            penalty += 15
            feedback.add("Avoid sequential characters")
        }

        // Repetitive characters penalty (e.g., "aaaa")
        val uniqueCharCount = password.toSet().size
        if (length > 4 && uniqueCharCount < length / 2) {
            penalty += 20
            feedback.add("Avoid repeating the same characters")
        }

        // Adjusted raw score calculation
        val rawScore = (entropyBits * 0.9) - penalty
        val clampedScore = rawScore.toInt().coerceIn(5, 100)

        val level = when {
            clampedScore < 25 || length < 6 -> PasswordStrengthLevel.VERY_WEAK
            clampedScore < 48 || length < 8 -> PasswordStrengthLevel.WEAK
            clampedScore < 72 -> PasswordStrengthLevel.MEDIUM
            clampedScore < 90 -> PasswordStrengthLevel.STRONG
            else -> PasswordStrengthLevel.VERY_STRONG
        }

        return PasswordStrengthResult(
            level = level,
            score = clampedScore,
            entropyBits = entropyBits,
            feedback = feedback
        )
    }
}

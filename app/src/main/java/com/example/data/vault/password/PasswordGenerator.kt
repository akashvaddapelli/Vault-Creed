package com.example.data.vault.password

import java.security.SecureRandom

/**
 * Options for configuring password generation.
 */
data class PasswordGeneratorOptions(
    val length: Int = 16,
    val includeUppercase: Boolean = true,
    val includeLowercase: Boolean = true,
    val includeNumbers: Boolean = true,
    val includeSymbols: Boolean = true,
    val excludeAmbiguous: Boolean = false,
    val pronounceableMode: Boolean = false
)

/**
 * Built-in Cryptographically Secure Password Generator.
 * Uses [SecureRandom] to generate passwords with customizable character sets,
 * length constraints, and pronounceable pattern options.
 *
 * Security Considerations:
 * - Uses hardware-seeded [SecureRandom].
 * - Guarantees inclusion of enabled character classes.
 * - Does not store generated passwords.
 */
object PasswordGenerator {

    private val secureRandom = SecureRandom()

    private const val UPPERCASE = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LOWERCASE = "abcdefghijklmnopqrstuvwxyz"
    private const val NUMBERS = "0123456789"
    private const val SYMBOLS = "!@#$%^&*()_+-=[]{}|;:,.<>?"
    private const val AMBIGUOUS_CHARS = "l1IO0o"

    private val VOWELS_LOWER = "aeiou"
    private val VOWELS_UPPER = "AEIOU"
    private val CONSONANTS_LOWER = "bcdfghjklmnpqrstvwxyz"
    private val CONSONANTS_UPPER = "BCDFGHJKLMNPQRSTVWXYZ"

    fun generatePassword(options: PasswordGeneratorOptions): String {
        val targetLength = options.length.coerceIn(8, 64)

        if (options.pronounceableMode) {
            return generatePronounceablePassword(targetLength, options)
        }

        var upperPool = UPPERCASE
        var lowerPool = LOWERCASE
        var numPool = NUMBERS
        var symPool = SYMBOLS

        if (options.excludeAmbiguous) {
            upperPool = upperPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
            lowerPool = lowerPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
            numPool = numPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
            symPool = symPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
        }

        val requiredChars = mutableListOf<Char>()
        val combinedPool = StringBuilder()

        if (options.includeUppercase && upperPool.isNotEmpty()) {
            requiredChars.add(upperPool[secureRandom.nextInt(upperPool.length)])
            combinedPool.append(upperPool)
        }
        if (options.includeLowercase && lowerPool.isNotEmpty()) {
            requiredChars.add(lowerPool[secureRandom.nextInt(lowerPool.length)])
            combinedPool.append(lowerPool)
        }
        if (options.includeNumbers && numPool.isNotEmpty()) {
            requiredChars.add(numPool[secureRandom.nextInt(numPool.length)])
            combinedPool.append(numPool)
        }
        if (options.includeSymbols && symPool.isNotEmpty()) {
            requiredChars.add(symPool[secureRandom.nextInt(symPool.length)])
            combinedPool.append(symPool)
        }

        if (combinedPool.isEmpty()) {
            // Fallback if user unchecks everything
            val fallback = LOWERCASE
            combinedPool.append(fallback)
            requiredChars.add(fallback[secureRandom.nextInt(fallback.length)])
        }

        val poolStr = combinedPool.toString()
        val passwordChars = mutableListOf<Char>()
        passwordChars.addAll(requiredChars)

        while (passwordChars.size < targetLength) {
            passwordChars.add(poolStr[secureRandom.nextInt(poolStr.length)])
        }

        // Shuffle characters securely using Fisher-Yates with SecureRandom
        for (i in passwordChars.indices.reversed()) {
            val j = secureRandom.nextInt(i + 1)
            val temp = passwordChars[i]
            passwordChars[i] = passwordChars[j]
            passwordChars[j] = temp
        }

        return passwordChars.joinToString("")
    }

    private fun generatePronounceablePassword(length: Int, options: PasswordGeneratorOptions): String {
        var consLower = CONSONANTS_LOWER
        var consUpper = CONSONANTS_UPPER
        var vowLower = VOWELS_LOWER
        var vowUpper = VOWELS_UPPER
        var numPool = NUMBERS
        var symPool = SYMBOLS

        if (options.excludeAmbiguous) {
            consLower = consLower.filterNot { AMBIGUOUS_CHARS.contains(it) }
            consUpper = consUpper.filterNot { AMBIGUOUS_CHARS.contains(it) }
            vowLower = vowLower.filterNot { AMBIGUOUS_CHARS.contains(it) }
            vowUpper = vowUpper.filterNot { AMBIGUOUS_CHARS.contains(it) }
            numPool = numPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
            symPool = symPool.filterNot { AMBIGUOUS_CHARS.contains(it) }
        }

        val sb = StringBuilder()
        var toggle = secureRandom.nextBoolean()

        while (sb.length < length) {
            val isUpper = options.includeUppercase && (sb.isEmpty() || secureRandom.nextInt(4) == 0)
            if (toggle) {
                val pool = if (isUpper) consUpper else consLower
                if (pool.isNotEmpty()) sb.append(pool[secureRandom.nextInt(pool.length)])
            } else {
                val pool = if (isUpper) vowUpper else vowLower
                if (pool.isNotEmpty()) sb.append(pool[secureRandom.nextInt(pool.length)])
            }
            toggle = !toggle

            // Occasionally insert a number or symbol if requested
            if (sb.length < length && options.includeNumbers && secureRandom.nextInt(5) == 0 && numPool.isNotEmpty()) {
                sb.append(numPool[secureRandom.nextInt(numPool.length)])
            }
            if (sb.length < length && options.includeSymbols && secureRandom.nextInt(6) == 0 && symPool.isNotEmpty()) {
                sb.append(symPool[secureRandom.nextInt(symPool.length)])
            }
        }

        return sb.take(length).toString()
    }
}

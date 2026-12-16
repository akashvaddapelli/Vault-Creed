package com.example.data.webvault

import java.io.IOException

/**
 * Scrubs API keys, OAuth/ID/refresh tokens, passwords, passphrases, and symmetric keys
 * from error messages and exceptions before they reach logs, SharedPreferences, Room, or UI.
 */
object WebVaultSecretSanitizer {
    private const val REDACTED = "[REDACTED]"

    private val QUERY_SECRET_REGEX = Regex(
        "(?i)([?&](?:key|api_key|apikey|refresh_token|id_token|access_token|token|password|passphrase)=)([^&#\\s]+)"
    )
    private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+")
    private val JSON_SECRET_REGEX = Regex(
        "(?i)(\"(?:key|apiKey|refresh_token|refreshToken|id_token|idToken|access_token|password|passphrase|masterKey|fileKey|k)\"\\s*:\\s*\")([^\"]*)(\")"
    )
    private val FORM_SECRET_REGEX = Regex(
        "(?i)((?:refresh_token|id_token|access_token|password|passphrase|api_key)=)([^&\\s]+)"
    )
    private val FIREBASE_KEY_REGEX = Regex("AIza[0-9A-Za-z_-]{8,}")
    private val JWT_REGEX = Regex("eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}(?:\\.[A-Za-z0-9_-]*)?")

    fun sanitizeMessage(
        rawMessage: String?,
        extraSecrets: Iterable<String> = emptyList(),
        fallback: String = "Sync error",
        extraSecretChars: Iterable<CharArray> = emptyList()
    ): String {
        var cleaned: String = rawMessage?.takeIf { it.isNotBlank() } ?: return fallback
        for (secret in extraSecrets) {
            if (secret.length >= 4) {
                cleaned = cleaned.replace(secret, REDACTED)
            }
        }
        for (secretChars in extraSecretChars) {
            if (secretChars.size >= 4) {
                cleaned = replaceCharArrayOccurrences(cleaned, secretChars, REDACTED)
            }
        }
        cleaned = QUERY_SECRET_REGEX.replace(cleaned) { "${it.groupValues[1]}$REDACTED" }
        cleaned = BEARER_REGEX.replace(cleaned) { "${it.groupValues[1]}$REDACTED" }
        cleaned = JSON_SECRET_REGEX.replace(cleaned) { "${it.groupValues[1]}$REDACTED${it.groupValues[3]}" }
        cleaned = FORM_SECRET_REGEX.replace(cleaned) { "${it.groupValues[1]}$REDACTED" }
        cleaned = FIREBASE_KEY_REGEX.replace(cleaned, REDACTED)
        cleaned = JWT_REGEX.replace(cleaned, REDACTED)
        return cleaned.trim().ifBlank { fallback }
    }

    fun sanitizeNullable(
        rawMessage: String?,
        extraSecrets: Iterable<String> = emptyList(),
        extraSecretChars: Iterable<CharArray> = emptyList()
    ): String? {
        if (rawMessage.isNullOrBlank()) return null
        return sanitizeMessage(rawMessage, extraSecrets, extraSecretChars = extraSecretChars)
    }

    fun sanitizeThrowable(
        throwable: Throwable,
        extraSecrets: Iterable<String> = emptyList(),
        fallbackMessage: String = "Sync request failed",
        extraSecretChars: Iterable<CharArray> = emptyList()
    ): Throwable {
        val secretsList = extraSecrets.filter { it.length >= 4 }
        val charsList = extraSecretChars.filter { it.size >= 4 }
        val rawCombined = buildString {
            throwable.message?.let { append(it) }
            val causeMsg = throwable.cause?.message
            if (!causeMsg.isNullOrBlank() && causeMsg != throwable.message) {
                if (isNotEmpty()) append(": ")
                append(causeMsg)
            }
        }
        val cleanMsg = sanitizeMessage(
            rawCombined.ifBlank { fallbackMessage },
            secretsList,
            fallbackMessage,
            charsList
        )
        // Always construct a fresh exception without the raw cause chain so no nested cause
        // retains unsanitized URLs, tokens, or credentials.
        return when (throwable) {
            is IllegalArgumentException -> IllegalArgumentException(cleanMsg)
            is IllegalStateException -> IllegalStateException(cleanMsg)
            is WebVaultFormatException -> WebVaultFormatException(cleanMsg)
            else -> IOException(cleanMsg)
        }
    }

    private fun replaceCharArrayOccurrences(
        input: String,
        target: CharArray,
        replacement: String
    ): String {
        if (target.isEmpty() || input.length < target.size) return input
        var out: StringBuilder? = null
        var i = 0
        while (i <= input.length - target.size) {
            var match = true
            for (j in target.indices) {
                if (input[i + j] != target[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                if (out == null) {
                    out = StringBuilder(input.length)
                    out.append(input, 0, i)
                }
                out.append(replacement)
                i += target.size
            } else {
                out?.append(input[i])
                i++
            }
        }
        if (out == null) return input
        while (i < input.length) {
            out.append(input[i++])
        }
        return out.toString()
    }
}

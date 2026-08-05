package com.example.data.vault.password

import java.net.URI
import java.util.Locale

/**
 * Validates and normalizes Website URLs for Password Vault credentials.
 *
 * Security & Validation Rules:
 * - Allows ONLY http:// and https:// URL schemes.
 * - Explicitly rejects dangerous schemes (javascript:, file:, data:, content:, intent:, about:).
 * - Normalizes missing scheme inputs (e.g., "example.com" -> "https://example.com").
 * - Never initiates network calls or contacts websites automatically.
 */
object WebsiteUrlValidator {

    private val DANGEROUS_SCHEMES = setOf(
        "javascript", "file", "data", "content", "intent", "about", "chrome", "android"
    )

    fun normalize(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return ""

        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("https://") || lower.startsWith("http://") -> trimmed
            DANGEROUS_SCHEMES.any { lower.startsWith("$it:") } -> ""
            else -> "https://$trimmed"
        }
    }

    fun isValid(input: String): Boolean {
        if (input.isBlank()) return true // Empty website is valid (optional field)
        val normalized = normalize(input)
        if (normalized.isBlank()) return false

        return try {
            val uri = URI(normalized)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            (scheme == "http" || scheme == "https") && !uri.host.isNull_or_empty_safe()
        } catch (_: Exception) {
            false
        }
    }

    private fun String?.isNull_or_empty_safe(): Boolean = this == null || this.trim().isEmpty()
}

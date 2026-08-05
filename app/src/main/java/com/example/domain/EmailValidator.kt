package com.example.domain

/**
 * Validates recovery email format.
 */
object EmailValidator {

    private val EMAIL_REGEX = Regex(
        "[a-zA-Z0-9\\+\\.\\_\\%\\-\\+]{1,256}" +
                "\\@" +
                "[a-zA-Z0-9][a-zA-Z0-9\\-]{0,64}" +
                "(" +
                "\\." +
                "[a-zA-Z0-9][a-zA-Z0-9\\-]{0,25}" +
                ")+"
    )

    fun isValidEmail(email: String): Boolean {
        val trimmed = email.trim()
        return trimmed.isNotEmpty() && EMAIL_REGEX.matches(trimmed)
    }

    fun getValidationMessage(email: String): String? {
        val trimmed = email.trim()
        if (trimmed.isEmpty()) {
            return "Email address is required."
        }
        if (!EMAIL_REGEX.matches(trimmed)) {
            return "Please enter a valid email address (e.g. name@domain.com)."
        }
        return null
    }
}

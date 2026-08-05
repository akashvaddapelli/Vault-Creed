package com.example.data.vault.password

/**
 * Organization Categories for Password Vault credentials.
 * Supports default preset categories and custom categories.
 *
 * Built on metadata architecture without duplicating password entries.
 */
object PasswordCategory {
    val DEFAULTS = listOf(
        "Banking",
        "Finance",
        "Shopping",
        "Social",
        "Email",
        "Entertainment",
        "Government",
        "Education",
        "Development",
        "Work",
        "Personal",
        "Other"
    )
}

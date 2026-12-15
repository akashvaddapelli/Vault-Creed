package com.example.data.model

/**
 * Standard data categories supported by the Vault ecosystem.
 * Designed to be easily extensible for future asset classes without breaking schema.
 */
enum class VaultCategoryType(val displayName: String) {
    IMAGES("Images"),
    VIDEOS("Videos"),
    DOCUMENTS("Documents"),
    PASSWORDS("Passwords"),
    NOTES("Notes"),
    EMAILS("Emails"),
    FAVORITES("Favorites"),
    RECENT("Recent"),
    
    // Extensible categories supported by data layer architecture
    AUDIO("Audio Recordings"),
    CONTACTS("Secure Contacts"),
    IDENTITY_CARDS("Identity Cards"),
    CERTIFICATES("Digital Certificates"),
    LICENSE_KEYS("License Keys"),
    EMAIL_ATTACHMENT("Email Attachments"),
    CUSTOM("Custom Category")
}

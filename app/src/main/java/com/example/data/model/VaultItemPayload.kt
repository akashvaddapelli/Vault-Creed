package com.example.data.model

enum class DocumentType {
    PDF,
    DOCX,
    DOC,
    XLSX,
    XLS,
    PPTX,
    PPT,
    TXT,
    CSV,
    JSON,
    XML,
    HTML,
    ZIP,
    RAR,
    SEVEN_ZIP,
    APK,
    OTHER
}

/**
 * Polymorphic category-specific payload model sealed interface.
 * Ensures every protected item type embeds the common [BaseVaultItem] metadata.
 * Strictly avoids metadata duplication by leveraging [BaseVaultItem] for shared attributes
 * like title, displayName, isPinned, tags, dates, and security profiles.
 */
sealed interface VaultItemPayload {
    val metadata: BaseVaultItem

    data class Image(
        override val metadata: BaseVaultItem,
        val width: Int = 0,
        val height: Int = 0,
        val orientationDegrees: Int = 0,
        val mimeType: String = "image/jpeg",
        val exifMetadataPlaceholder: Map<String, String> = emptyMap(),
        val isHdr: Boolean? = null,
        val colorSpace: String? = null,
        val bitDepth: Int? = null,
        val hasAlphaChannel: Boolean? = null,
        val contentFingerprint: String? = null
    ) : VaultItemPayload

    data class Video(
        override val metadata: BaseVaultItem,
        val durationMs: Long = 0L,
        val width: Int = 0,
        val height: Int = 0,
        val codecPlaceholder: String = "h264",
        val frameRatePlaceholder: Float = 30.0f,
        val mimeType: String = "video/mp4"
    ) : VaultItemPayload

    data class Document(
        override val metadata: BaseVaultItem,
        val documentType: DocumentType = DocumentType.PDF,
        val pageCount: Int? = null,
        val mimeType: String = "application/pdf",
        val extension: String = "",
        val documentCategory: String = "Other"
    ) : VaultItemPayload

    data class Password(
        override val metadata: BaseVaultItem,
        val websiteUrl: String = "",
        val username: String = "",
        val email: String = "",
        val encryptedPasswordRef: String = "",
        val recoveryEmail: String = "",
        val passwordStrength: String = "Medium",
        val strengthScorePlaceholder: Int = 0,
        val iconUrlPlaceholder: String? = null,
        val passwordFingerprint: String = "",
        val categoryName: String = "Personal",
        val collectionsJson: String = "[]",
        val expiryIntervalDays: Long = 0L,
        val historyJson: String = "[]",
        val encryptedSensitiveFields: String = ""
    ) : VaultItemPayload

    data class Note(
        override val metadata: BaseVaultItem,
        val encryptedContentRef: String = "",
        val characterCount: Int = 0,
        val wordCount: Int = 0
    ) : VaultItemPayload

    data class Email(
        override val metadata: BaseVaultItem,
        val emailAddress: String = "",
        val accountName: String = "",
        val provider: String = "Generic IMAP/SMTP",
        val recoveryEmail: String = "",
        val threadCount: Int = 1,
        val encryptedSensitiveFields: String = ""
    ) : VaultItemPayload

    data class Generic(
        override val metadata: BaseVaultItem,
        val customProperties: Map<String, String> = emptyMap()
    ) : VaultItemPayload
}

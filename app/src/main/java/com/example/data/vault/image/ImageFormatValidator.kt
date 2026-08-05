package com.example.data.vault.image

import java.util.Locale

/**
 * Helper validator for image MIME types and file extensions.
 * Supported formats: JPEG, PNG, WEBP, HEIF, HEIC, GIF.
 */
object ImageFormatValidator {

    val SUPPORTED_MIME_TYPES = setOf(
        "image/jpeg",
        "image/jpg",
        "image/png",
        "image/webp",
        "image/heif",
        "image/heic",
        "image/gif"
    )

    val SUPPORTED_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heif", "heic", "gif"
    )

    fun isSupportedMimeType(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        val normalized = mimeType.trim().lowercase(Locale.ROOT)
        return SUPPORTED_MIME_TYPES.contains(normalized)
    }

    fun isSupportedExtension(extension: String?): Boolean {
        if (extension.isNullOrBlank()) return false
        val normalized = extension.trim().lowercase(Locale.ROOT)
        return SUPPORTED_EXTENSIONS.contains(normalized)
    }

    fun isSupported(mimeType: String?, extension: String?): Boolean {
        return isSupportedMimeType(mimeType) || isSupportedExtension(extension)
    }

    fun normalizeMimeType(mimeType: String?, displayName: String?): String {
        if (!mimeType.isNullOrBlank() && isSupportedMimeType(mimeType)) {
            return mimeType.trim().lowercase(Locale.ROOT)
        }
        val ext = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heif" -> "image/heif"
            "heic" -> "image/heic"
            "gif" -> "image/gif"
            else -> mimeType ?: "image/jpeg"
        }
    }
}

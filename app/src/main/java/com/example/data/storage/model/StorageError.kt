package com.example.data.storage.model

/**
 * Domain-level error hierarchy for storage operations.
 * Isolates UI and domain handlers from lower-level I/O, security, or database exceptions.
 */
sealed class StorageError(
    override val message: String,
    open val causeThrowable: Throwable? = null
) : Exception(message, causeThrowable) {

    data class StorageUnavailable(
        override val message: String = "Target storage media or directory is currently unavailable.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class PermissionDenied(
        override val message: String = "Insufficient system permissions to perform storage operation.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class CorruptedData(
        override val message: String = "Payload data is corrupted or cannot be parsed.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class InvalidMetadata(
        override val message: String = "Vault item metadata failed structural validation.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class IntegrityFailure(
        override val message: String = "Checksum or cryptographic hash mismatch detected.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class ImportFailed(
        override val message: String = "Failed to import asset from external source.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class ExportFailed(
        override val message: String = "Failed to export vault item to requested destination.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class ItemNotFound(
        val itemId: String,
        override val message: String = "Vault item with ID '$itemId' was not found.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class InsufficientSpace(
        val requiredBytes: Long,
        override val message: String = "Insufficient storage space available ($requiredBytes bytes required).",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)

    data class UnknownFailure(
        override val message: String = "An unexpected storage failure occurred.",
        override val causeThrowable: Throwable? = null
    ) : StorageError(message, causeThrowable)
}

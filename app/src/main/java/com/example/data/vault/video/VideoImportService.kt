package com.example.data.vault.video

import android.content.Context
import android.net.Uri
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultItemPayload

/**
 * Metadata model extracted safely from video header without full video decoding.
 */
data class ExtractedVideoMetadata(
    val displayName: String,
    val mimeType: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val frameRate: Float,
    val codecName: String,
    val bitrate: Long,
    val sizeBytes: Long,
    val creationTimeMs: Long,
    val rotationDegrees: Int,
    val checksum: String = ""
)

/**
 * Result of video import operation.
 */
sealed class VideoImportResult {
    data class Success(val itemPayload: VaultItemPayload.Video) : VideoImportResult()
    data class Duplicate(val existingItemId: String, val displayName: String) : VideoImportResult()
    data class Error(val reason: String, val cause: Throwable? = null) : VideoImportResult()
}

/**
 * Contract for secure SAF-based video ingestion, validation, metadata extraction,
 * hardware-backed AES-256-GCM encryption, thumbnail generation, and metadata indexing.
 */
interface VideoImportService {
    /**
     * Imports a video from SAF URI.
     * Validates MIME and magic bytes header, extracts safe metadata, checks for duplicates,
     * encrypts payload, generates encrypted thumbnail, saves Room metadata, and logs audit event.
     */
    suspend fun importVideoFromUri(
        context: Context,
        uri: Uri,
        customTitle: String? = null,
        collectionName: String = "Personal"
    ): VideoImportResult

    /**
     * Batch imports multiple video URIs with progress callback.
     */
    suspend fun batchImportVideos(
        context: Context,
        uris: List<Uri>,
        collectionName: String = "Personal",
        onProgress: (processed: Int, total: Int, currentName: String) -> Unit
    ): List<VideoImportResult>

    /**
     * Checks if a MIME type or file extension is supported.
     */
    fun isSupportedVideoFormat(mimeType: String?, extension: String?): Boolean
}

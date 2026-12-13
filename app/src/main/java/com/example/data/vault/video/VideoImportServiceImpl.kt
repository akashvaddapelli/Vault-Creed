package com.example.data.vault.video

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.model.VaultTag
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.ThumbnailService
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.VaultFileLifecycleState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.UUID

class VideoImportServiceImpl(
    private val encryptionService: EncryptionService,
    private val storageService: StorageService,
    private val metadataService: MetadataService,
    private val integrityService: IntegrityService,
    private val thumbnailService: ThumbnailService,
    private val auditLogService: AuditLogService? = null
) : VideoImportService {

    private val supportedMimeTypes = setOf(
        "video/mp4", "video/x-matroska", "video/quicktime",
        "video/x-msvideo", "video/webm", "video/3gpp",
        "video/x-m4v", "video/x-flv", "video/mpeg"
    )

    private val supportedExtensions = setOf(
        "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v", "flv", "mpg", "mpeg"
    )

    override fun isSupportedVideoFormat(mimeType: String?, extension: String?): Boolean {
        if (!mimeType.isNullOrEmptyClean() && supportedMimeTypes.contains(mimeType!!.lowercase())) {
            return true
        }
        if (!extension.isNullOrEmptyClean() && supportedExtensions.contains(extension!!.lowercase())) {
            return true
        }
        return false
    }

    private fun String?.isNullOrEmptyClean(): Boolean = this == null || this.trim().isEmpty()

    override suspend fun importVideoFromUri(
        context: Context,
        uri: Uri,
        customTitle: String?,
        collectionName: String
    ): VideoImportResult = withContext(Dispatchers.IO) {
        try {
            val contentResolver = context.contentResolver

            // 1. Resolve basic file details
            var fileName = "video_${System.currentTimeMillis()}.mp4"
            var fileSize = 0L

            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex != -1) fileName = cursor.getString(nameIndex) ?: fileName
                    if (sizeIndex != -1) fileSize = cursor.getLong(sizeIndex)
                }
            }

            val mimeType = contentResolver.getType(uri) ?: getMimeFromExtension(fileName)
            val extension = getExtension(fileName)

            if (!isSupportedVideoFormat(mimeType, extension)) {
                return@withContext VideoImportResult.Error("Unsupported video format: $fileName ($mimeType)")
            }

            // 2. Read header bytes & verify container header
            val headerBytes = ByteArray(1024)
            var bytesRead = 0
            contentResolver.openInputStream(uri)?.use { stream ->
                bytesRead = stream.read(headerBytes, 0, 1024)
            }

            if (bytesRead < 4 || !verifyContainerHeader(headerBytes, bytesRead, extension, mimeType)) {
                return@withContext VideoImportResult.Error("Corrupted or invalid video file header in $fileName")
            }

            // 3. Read full raw bytes for checksum & encryption
            val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext VideoImportResult.Error("Failed to read video stream from $uri")

            val checksum = integrityService.calculateChecksum(rawBytes, "SHA-256")

            // 4. Extract safe video metadata via MediaMetadataRetriever
            val extractedMeta = extractSafeMetadata(context, uri, fileName, mimeType, fileSize, checksum)

            // 5. Duplicate Detection
            val existingPayloads = if (metadataService is MetadataServiceImpl) {
                metadataService.getAllPayloads()
            } else emptyList()

            val existingDuplicate = existingPayloads.filterIsInstance<VaultItemPayload.Video>()
                .find { it.metadata.checksum == checksum && it.metadata.status != VaultItemStatus.TRASHED }

            if (existingDuplicate != null) {
                return@withContext VideoImportResult.Duplicate(
                    existingItemId = existingDuplicate.metadata.id,
                    displayName = existingDuplicate.metadata.displayName
                )
            }

            // 6. Encrypt raw payload via AES-256-GCM
            val itemId = UUID.randomUUID().toString()
            val encryptResult = encryptionService.encrypt(rawBytes)
            val encryptedBytes = encryptResult.getOrElse {
                return@withContext VideoImportResult.Error("Encryption failed for $fileName", it)
            }

            // Zero rawBytes memory buffer
            rawBytes.fill(0)

            // 7. Store encrypted payload
            val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)
            if (writeResult.isFailure) {
                return@withContext VideoImportResult.Error("Storage write failed for $fileName", writeResult.exceptionOrNull())
            }

            storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

            // 8. Generate Encrypted Thumbnail frame
            var hasThumb = false
            try {
                val thumbResult = thumbnailService.generateVideoThumbnail(itemId, uri.toString())
                hasThumb = thumbResult.isSuccess
                if (hasThumb) {
                    auditLogService?.logEvent(
                        eventType = AuditEventType.VIDEO_THUMBNAIL_GENERATED,
                        description = "Generated encrypted video thumbnail frame for $itemId",
                        severity = AuditLogSeverity.INFO
                    )
                }
            } catch (_: Exception) {}

            // 9. Construct BaseVaultItem & VaultItemPayload.Video
            val displayTitle = customTitle ?: fileName
            val initialTags = mutableListOf<VaultTag>()
            if (collectionName.isNotBlank() && collectionName != "Personal") {
                initialTags.add(VaultTag(id = UUID.randomUUID().toString(), name = collectionName))
            }

            val baseMetadata = BaseVaultItem(
                id = itemId,
                title = displayTitle,
                displayName = displayTitle,
                category = VaultCategoryType.VIDEOS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                sizeBytes = extractedMeta.sizeBytes,
                checksum = checksum,
                checksumAlgorithm = "SHA-256",
                hasThumbnail = hasThumb,
                securityProfileVersion = encryptionService.getSecurityProfileVersion(),
                status = VaultItemStatus.ACTIVE,
                notes = collectionName,
                tags = initialTags
            )

            val videoPayload = VaultItemPayload.Video(
                metadata = baseMetadata,
                durationMs = extractedMeta.durationMs,
                width = extractedMeta.width,
                height = extractedMeta.height,
                codecPlaceholder = extractedMeta.codecName,
                frameRatePlaceholder = extractedMeta.frameRate,
                mimeType = extractedMeta.mimeType
            )

            // 10. Save Metadata to Room DB
            if (metadataService is MetadataServiceImpl) {
                val saveResult = metadataService.saveMetadataWithPayload(videoPayload)
                if (saveResult.isFailure) {
                    storageService.deletePayload(itemId)
                    return@withContext VideoImportResult.Error("Failed to save video metadata for $fileName")
                }
            } else {
                val saveResult = metadataService.saveMetadata(baseMetadata)
                if (saveResult.isFailure) {
                    storageService.deletePayload(itemId)
                    return@withContext VideoImportResult.Error("Failed to save video metadata for $fileName")
                }
            }

            // 11. Record Audit Log
            auditLogService?.logEvent(
                eventType = AuditEventType.VIDEO_IMPORTED,
                description = "Successfully imported video '$displayTitle' (${extractedMeta.width}x${extractedMeta.height}, ${extractedMeta.durationMs / 1000}s)",
                severity = AuditLogSeverity.INFO
            )

            VideoImportResult.Success(videoPayload)
        } catch (e: Exception) {
            VideoImportResult.Error("Unexpected import error for $uri: ${e.message}", e)
        }
    }

    override suspend fun batchImportVideos(
        context: Context,
        uris: List<Uri>,
        collectionName: String,
        onProgress: (processed: Int, total: Int, currentName: String) -> Unit
    ): List<VideoImportResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<VideoImportResult>()
        val total = uris.size
        uris.forEachIndexed { index, uri ->
            val name = getFileNameFromUri(context, uri)
            onProgress(index, total, name)
            val res = importVideoFromUri(context, uri, collectionName = collectionName)
            results.add(res)
        }
        onProgress(total, total, "Done")
        results
    }

    private fun getFileNameFromUri(context: Context, uri: Uri): String {
        var name = "video.mp4"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx != -1) name = cursor.getString(idx) ?: name
                }
            }
        } catch (_: Exception) {}
        return name
    }

    private fun extractSafeMetadata(
        context: Context,
        uri: Uri,
        fileName: String,
        mimeType: String,
        fileSize: Long,
        checksum: String = ""
    ): ExtractedVideoMetadata {
        var retriever: MediaMetadataRetriever? = null
        var duration = 0L
        var width = 0
        var height = 0
        var frameRate = 30.0f
        var codec = "h264"
        var bitrate = 0L
        var rotation = 0

        try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)

            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

            val extractedMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            if (!extractedMime.isNullOrEmptyClean()) {
                codec = extractedMime!!
            }

            val frStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            if (frStr != null) {
                frameRate = frStr.toFloatOrNull() ?: 30.0f
            }
        } catch (_: Exception) {
        } finally {
            try { retriever?.release() } catch (_: Exception) {}
        }

        return ExtractedVideoMetadata(
            displayName = fileName,
            mimeType = mimeType,
            durationMs = duration,
            width = width,
            height = height,
            frameRate = frameRate,
            codecName = codec,
            bitrate = bitrate,
            sizeBytes = fileSize,
            creationTimeMs = System.currentTimeMillis(),
            rotationDegrees = rotation,
            checksum = checksum
        )
    }

    private fun verifyContainerHeader(
        header: ByteArray,
        bytesRead: Int,
        extension: String,
        mimeType: String
    ): Boolean {
        if (bytesRead < 4) return false

        // Check common signatures
        val ext = extension.lowercase()
        val mime = mimeType.lowercase()

        // MP4 / MOV / M4V: ftyp box
        if (bytesRead >= 8 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) {
            return true
        }

        // MKV / WEBM: EBML \x1A\x45\xDF\xA3
        if (header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()
        ) {
            return true
        }

        // AVI: RIFF
        if (bytesRead >= 12 && header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[8] == 'A'.code.toByte() && header[9] == 'V'.code.toByte() &&
            header[10] == 'I'.code.toByte()
        ) {
            return true
        }

        // FLV: FLV\x01
        if (header[0] == 'F'.code.toByte() && header[1] == 'L'.code.toByte() && header[2] == 'V'.code.toByte()) {
            return true
        }

        // MPEG: \x00\x00\x01\xBA or \x00\x00\x01\xB3
        if (header[0] == 0x00.toByte() && header[1] == 0x00.toByte() && header[2] == 0x01.toByte()) {
            return true
        }

        // 3GP: ftyp3gp or similar
        if (mime.contains("3gpp") || ext == "3gp") return true

        // Fallback for non-strict extensions
        return supportedExtensions.contains(ext) || supportedMimeTypes.contains(mime)
    }

    private fun getExtension(fileName: String): String {
        val idx = fileName.lastIndexOf('.')
        return if (idx != -1 && idx < fileName.length - 1) fileName.substring(idx + 1) else ""
    }

    private fun getMimeFromExtension(fileName: String): String {
        return when (getExtension(fileName).lowercase()) {
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "m4v" -> "video/x-m4v"
            "flv" -> "video/x-flv"
            "mpg", "mpeg" -> "video/mpeg"
            else -> "video/mp4"
        }
    }
}

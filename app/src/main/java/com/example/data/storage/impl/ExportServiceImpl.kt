package com.example.data.storage.impl

import android.content.Context
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.ExportService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.ExportDestination
import com.example.data.storage.model.ExportDestinationMode
import com.example.data.storage.model.StorageError
import com.example.data.vault.video.ChunkedVideoCrypto
import java.io.File
import java.io.FileOutputStream

/**
 * Implementation of [ExportService] providing secure temporary or permanent asset export from the vault.
 */
class ExportServiceImpl(
    private val context: Context,
    private val storageService: StorageService,
    private val encryptionService: EncryptionService,
    private val metadataService: MetadataService
) : ExportService {

    private val exportCacheDir: File by lazy {
        File(context.cacheDir, "vault_exports").apply {
            if (!exists()) mkdirs()
        }
    }

    override suspend fun exportItem(
        itemId: String,
        destination: ExportDestination
    ): Result<String> {
        return try {
            val metadataResult = metadataService.getMetadata(itemId)
            val metadata = metadataResult.getOrNull() ?: return Result.failure(StorageError.ItemNotFound(itemId))

            val fileName = metadata.displayName.ifEmpty { "${metadata.id}.bin" }

            val outputFile = when (destination.mode) {
                ExportDestinationMode.TEMPORARY_CACHE,
                ExportDestinationMode.SECURE_SHARE_SHEET,
                ExportDestinationMode.EXTERNAL_APP -> {
                    File(exportCacheDir, fileName)
                }
                ExportDestinationMode.PERMANENT_STORAGE -> {
                    val targetPath = destination.targetUriPath ?: return Result.failure(StorageError.ExportFailed("Target URI path missing for permanent export"))
                    File(targetPath)
                }
            }

            val storageImpl = storageService as? StorageServiceImpl
            val resolvedFile = storageImpl?.resolvePayloadFileForRead(itemId)?.getOrNull()
            if (resolvedFile != null && ChunkedVideoCrypto.isV2File(resolvedFile)) {
                val streamResult = try {
                    FileOutputStream(outputFile).use { fos ->
                        ChunkedVideoCrypto.decryptV2FileToStream(
                            file = resolvedFile,
                            fileId = itemId,
                            outputStream = fos,
                            encryptionService = encryptionService
                        )
                    }
                } catch (e: Exception) {
                    runCatching { outputFile.delete() }
                    Result.failure(e)
                }
                streamResult.getOrElse {
                    runCatching { outputFile.delete() }
                    return Result.failure(StorageError.ExportFailed("Failed to stream-decrypt v2 payload for export", it))
                }
            } else {
                val encryptedPayloadResult = storageService.readEncryptedPayload(itemId)
                val encryptedBytes = encryptedPayloadResult.getOrElse {
                    return Result.failure(StorageError.ExportFailed("Failed to read encrypted payload", it))
                }

                val decryptResult = encryptionService.decrypt(encryptedBytes)
                val decryptedBytes = decryptResult.getOrElse {
                    return Result.failure(StorageError.ExportFailed("Failed to decrypt payload for export", it))
                }

                try {
                    outputFile.writeBytes(decryptedBytes)
                } finally {
                    decryptedBytes.fill(0)
                }
            }

            // Update metadata lastExportedAt timestamp
            metadataService.updateMetadata(itemId) { item ->
                item.copy(lastExportedAt = System.currentTimeMillis())
            }

            Result.success(outputFile.absolutePath)
        } catch (e: Exception) {
            Result.failure(StorageError.ExportFailed("Export failed", e))
        }
    }

    override suspend fun clearExportedCache(): Result<Unit> {
        return try {
            exportCacheDir.listFiles()?.forEach { it.delete() }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

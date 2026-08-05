package com.example.data.vault.email

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import java.io.File
import java.util.UUID

class EmailImportServiceImpl(
    private val context: Context,
    private val storageRepository: StorageRepository,
    private val metadataService: MetadataService,
    private val auditLogService: AuditLogService? = null
) : EmailImportService {

    override suspend fun createEmailAccount(
        displayName: String,
        contentPayload: EmailContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>
    ): Result<BaseVaultItem> {
        return try {
            val itemId = UUID.randomUUID().toString()

            val baseItem = BaseVaultItem(
                id = itemId,
                title = displayName,
                displayName = displayName,
                category = VaultCategoryType.EMAILS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = isFavorite,
                isPinned = isPinned,
                tags = tags,
                version = 1
            )

            val payload = VaultItemPayload.Email(
                metadata = baseItem,
                emailAddress = contentPayload.emailAddress,
                accountName = displayName,
                provider = contentPayload.provider,
                recoveryEmail = contentPayload.recoveryEmail,
                threadCount = contentPayload.attachments.size
            )

            val rawBytes = contentPayload.toJsonString().toByteArray(Charsets.UTF_8)
            val saveResult = storageRepository.saveItem(payload, rawBytes)
            rawBytes.fill(0) // Secure zero-memory wipe

            if (saveResult.isSuccess) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.EMAIL_CREATED,
                    description = "Created secure email record for: ${contentPayload.emailAddress}",
                    severity = AuditLogSeverity.INFO
                )
            }
            saveResult
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun updateEmailAccount(
        itemId: String,
        displayName: String,
        contentPayload: EmailContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>
    ): Result<BaseVaultItem> {
        return try {
            val existingMeta = metadataService.getMetadata(itemId).getOrNull()
                ?: return Result.failure(Exception("Email record $itemId not found"))

            val updatedMeta = existingMeta.copy(
                title = displayName,
                displayName = displayName,
                modifiedAt = System.currentTimeMillis(),
                isFavorite = isFavorite,
                isPinned = isPinned,
                tags = tags,
                version = existingMeta.version + 1
            )

            val payload = VaultItemPayload.Email(
                metadata = updatedMeta,
                emailAddress = contentPayload.emailAddress,
                accountName = displayName,
                provider = contentPayload.provider,
                recoveryEmail = contentPayload.recoveryEmail,
                threadCount = contentPayload.attachments.size
            )

            val rawBytes = contentPayload.toJsonString().toByteArray(Charsets.UTF_8)
            val saveResult = storageRepository.saveItem(payload, rawBytes)
            rawBytes.fill(0) // Secure zero-memory wipe

            if (saveResult.isSuccess) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.EMAIL_UPDATED,
                    description = "Updated secure email record: $displayName",
                    severity = AuditLogSeverity.INFO
                )
            }
            saveResult
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun addAttachment(
        emailItemId: String,
        uri: Uri,
        filename: String
    ): Result<BaseVaultItem> {
        return try {
            // Read raw attachment bytes
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(Exception("Cannot open input stream for attachment Uri"))
            val rawBytes = inputStream.use { it.readBytes() }

            val attachmentId = UUID.randomUUID().toString()
            val mimeType = context.contentResolver.getType(uri) ?: getMimeTypeFromFilename(filename)

            // Save attachment file to storage repository as a Generic payload
            val attachmentMeta = BaseVaultItem(
                id = attachmentId,
                title = filename,
                category = VaultCategoryType.DOCUMENTS,
                status = VaultItemStatus.ACTIVE,
                sizeBytes = rawBytes.size.toLong()
            )
            val attachmentPayload = VaultItemPayload.Generic(metadata = attachmentMeta)
            
            val saveAttachResult = storageRepository.saveItem(attachmentPayload, rawBytes)
            rawBytes.fill(0) // Secure zero-memory wipe

            if (saveAttachResult.isFailure) {
                return Result.failure(saveAttachResult.exceptionOrNull() ?: Exception("Attachment save failed"))
            }

            // Now read existing email payload, parse it, append attachment, and write back
            val emailBytesResult = storageRepository.getItemRawBytes(emailItemId)
            if (emailBytesResult.isFailure) {
                return Result.failure(emailBytesResult.exceptionOrNull() ?: Exception("Failed to read parent email payload"))
            }

            val emailBytes = emailBytesResult.getOrThrow()
            val emailJsonStr = String(emailBytes, Charsets.UTF_8)
            emailBytes.fill(0) // Secure zero-memory wipe

            val emailPayload = EmailContentPayload.fromJsonString(emailJsonStr)
            
            val updatedAttachments = emailPayload.attachments.toMutableList().apply {
                add(
                    EmailAttachment(
                        id = attachmentId,
                        filename = filename,
                        mimeType = mimeType,
                        sizeBytes = attachmentMeta.sizeBytes,
                        encryptedFileRef = attachmentId
                    )
                )
            }

            val updatedPayload = emailPayload.copy(attachments = updatedAttachments)

            // Save the updated email payload
            val updateResult = updateEmailAccount(
                itemId = emailItemId,
                displayName = updatedPayload.displayName,
                contentPayload = updatedPayload,
                isFavorite = false, // Keep existing values - we will read them from DB or load existing below
                isPinned = false,
                tags = emptyList()
            )

            // Let's actually read existing favorites, pinned, tags so we don't clear them!
            val parentMeta = metadataService.getMetadata(emailItemId).getOrNull()
            if (parentMeta != null) {
                val finalUpdate = updateEmailAccount(
                    itemId = emailItemId,
                    displayName = parentMeta.title,
                    contentPayload = updatedPayload,
                    isFavorite = parentMeta.isFavorite,
                    isPinned = parentMeta.isPinned,
                    tags = parentMeta.tags
                )
                if (finalUpdate.isSuccess) {
                    auditLogService?.logEvent(
                        eventType = AuditEventType.EMAIL_ATTACHMENT_IMPORTED,
                        description = "Imported attachment $filename to email ${parentMeta.title}",
                        severity = AuditLogSeverity.INFO
                    )
                    return Result.success(finalUpdate.getOrThrow())
                }
            }

            return Result.success(updateResult.getOrThrow())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun deleteAttachment(
        emailItemId: String,
        attachmentId: String
    ): Result<BaseVaultItem> {
        return try {
            // Delete attachment payload from disk
            val deleteAttachResult = storageRepository.deleteItem(attachmentId)
            if (deleteAttachResult.isFailure) {
                return Result.failure(deleteAttachResult.exceptionOrNull() ?: Exception("Attachment deletion failed"))
            }

            // Read, update, and save parent email payload
            val emailBytesResult = storageRepository.getItemRawBytes(emailItemId)
            if (emailBytesResult.isFailure) {
                return Result.failure(emailBytesResult.exceptionOrNull() ?: Exception("Failed to read email payload"))
            }

            val emailBytes = emailBytesResult.getOrThrow()
            val emailJsonStr = String(emailBytes, Charsets.UTF_8)
            emailBytes.fill(0) // Secure zero-memory wipe

            val emailPayload = EmailContentPayload.fromJsonString(emailJsonStr)
            val updatedAttachments = emailPayload.attachments.filter { it.id != attachmentId }
            val updatedPayload = emailPayload.copy(attachments = updatedAttachments)

            val parentMeta = metadataService.getMetadata(emailItemId).getOrNull()
                ?: return Result.failure(Exception("Parent email metadata not found"))

            val finalUpdate = updateEmailAccount(
                itemId = emailItemId,
                displayName = parentMeta.title,
                contentPayload = updatedPayload,
                isFavorite = parentMeta.isFavorite,
                isPinned = parentMeta.isPinned,
                tags = parentMeta.tags
            )

            if (finalUpdate.isSuccess) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.EMAIL_ATTACHMENT_DELETED,
                    description = "Deleted attachment ID $attachmentId from email ${parentMeta.title}",
                    severity = AuditLogSeverity.INFO
                )
            }
            finalUpdate
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun getMimeTypeFromFilename(filename: String): String {
        val ext = filename.substringAfterLast(".", "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}

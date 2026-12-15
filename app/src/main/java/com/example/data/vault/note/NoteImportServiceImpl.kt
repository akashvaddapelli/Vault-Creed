package com.example.data.vault.note

import android.content.Context
import android.net.Uri
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.StorageError
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.note.model.NoteVersion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

class NoteImportServiceImpl(
    private val context: Context,
    private val storageRepository: StorageRepository,
    private val metadataService: MetadataService,
    private val encryptionService: EncryptionService,
    private val auditLogService: AuditLogService? = null
) : NoteImportService {

    override suspend fun createNote(
        title: String,
        contentPayload: NoteContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>
    ): Result<BaseVaultItem> {
        return try {
            val itemId = UUID.randomUUID().toString()
            
            // Calculate word & character counts
            val plainText = contentPayload.plainTextContent
            val charCount = plainText.length
            val wordCount = calculateWordCount(plainText)
            val readingTime = calculateReadingTime(wordCount)

            val finalizedPayload = contentPayload.copy(
                wordCount = wordCount,
                readingTimeEstimate = readingTime
            )

            val baseItem = BaseVaultItem(
                id = itemId,
                title = title,
                category = VaultCategoryType.NOTES,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = isFavorite,
                isPinned = isPinned,
                tags = tags,
                version = 1
            )

            val payload = VaultItemPayload.Note(
                metadata = baseItem,
                encryptedContentRef = itemId,
                characterCount = charCount,
                wordCount = wordCount
            )

            val rawBytes = finalizedPayload.toJsonString().toByteArray(Charsets.UTF_8)
            val saveResult = storageRepository.saveItem(payload, rawBytes)
            rawBytes.fill(0) // Secure zero-memory wipe

            if (saveResult.isSuccess) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.NOTE_CREATED,
                    description = "Created secure note: $title",
                    severity = AuditLogSeverity.INFO
                )
            }
            saveResult
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun updateNote(
        itemId: String,
        title: String,
        contentPayload: NoteContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>,
        modificationSummary: String
    ): Result<BaseVaultItem> {
        return try {
            // Load existing metadata to increment version
            val existingMeta = metadataService.getMetadata(itemId).getOrNull()
                ?: return Result.failure(Exception("Note $itemId not found"))

            val newVersionNumber = existingMeta.version + 1

            // Save the *current* state as a previous version in the Storage Engine before overwriting!
            // Read existing note bytes first
            val existingBytesResult = storageRepository.getItemRawBytes(itemId)
            if (existingBytesResult.isSuccess) {
                val existingBytes = existingBytesResult.getOrThrow()
                val previousVersionRef = "${itemId}_v${existingMeta.version}"
                
                // Save previous content reference encrypted using StorageRepository
                val prevVersionPayload = VaultItemPayload.Generic(
                    metadata = BaseVaultItem(
                        id = previousVersionRef,
                        title = "Version ${existingMeta.version} of $title",
                        category = VaultCategoryType.NOTES,
                        status = VaultItemStatus.VERSION_SNAPSHOT,
                        isVersionSnapshot = true,
                        parentNoteId = itemId
                    )
                )
                storageRepository.saveItem(prevVersionPayload, existingBytes)
                existingBytes.fill(0) // Secure zero-memory wipe

                // Append this version reference to history
                val updatedVersions = contentPayload.versions.toMutableList().apply {
                    add(
                        NoteVersion(
                            versionNumber = existingMeta.version,
                            timestamp = existingMeta.modifiedAt,
                            modificationSummary = modificationSummary.ifBlank { "Minor edits" },
                            encryptedContentRef = previousVersionRef
                        )
                    )
                }

                val plainText = contentPayload.plainTextContent
                val charCount = plainText.length
                val wordCount = calculateWordCount(plainText)
                val readingTime = calculateReadingTime(wordCount)

                val finalizedPayload = contentPayload.copy(
                    wordCount = wordCount,
                    readingTimeEstimate = readingTime,
                    versions = updatedVersions
                )

                val updatedMeta = existingMeta.copy(
                    title = title,
                    displayName = title,
                    modifiedAt = System.currentTimeMillis(),
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    tags = tags,
                    version = newVersionNumber
                )

                val payload = VaultItemPayload.Note(
                    metadata = updatedMeta,
                    encryptedContentRef = itemId,
                    characterCount = charCount,
                    wordCount = wordCount
                )

                val rawBytes = finalizedPayload.toJsonString().toByteArray(Charsets.UTF_8)
                val saveResult = storageRepository.saveItem(payload, rawBytes)
                rawBytes.fill(0) // Secure zero-memory wipe

                if (saveResult.isSuccess) {
                    auditLogService?.logEvent(
                        eventType = AuditEventType.NOTE_UPDATED,
                        description = "Updated note: $title to version $newVersionNumber",
                        severity = AuditLogSeverity.INFO
                    )
                    auditLogService?.logEvent(
                        eventType = AuditEventType.NOTE_VERSION_CREATED,
                        description = "Created note version: $newVersionNumber",
                        severity = AuditLogSeverity.INFO
                    )
                }
                saveResult
            } else {
                Result.failure(Exception("Failed to read existing note for history creation"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun importNoteFromUri(uri: Uri, customTitle: String?): Flow<NoteImportState> = flow {
        emit(NoteImportState.Preparing)
        emit(NoteImportState.Validating(uri.toString()))

        try {
            // Read text from URI
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw StorageError.ImportFailed("Cannot open input stream for note URI")
            
            val reader = BufferedReader(InputStreamReader(inputStream))
            val stringBuilder = StringBuilder()
            var line: String? = reader.readLine()
            while (line != null) {
                stringBuilder.append(line).append("\n")
                line = reader.readLine()
            }
            reader.close()
            inputStream.close()

            val textContent = stringBuilder.toString()
            val extractedTitle = customTitle ?: getFileNameFromUri(uri) ?: "Imported Note"

            emit(NoteImportState.Encrypting)

            val wordCount = calculateWordCount(textContent)
            val readingTime = calculateReadingTime(wordCount)

            val payload = NoteContentPayload(
                markdownContent = textContent,
                plainTextContent = textContent,
                wordCount = wordCount,
                readingTimeEstimate = readingTime
            )

            val createResult = createNote(
                title = extractedTitle,
                contentPayload = payload
            )

            if (createResult.isSuccess) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.NOTE_CREATED,
                    description = "Imported secure note: $extractedTitle",
                    severity = AuditLogSeverity.INFO
                )
                emit(NoteImportState.Success(createResult.getOrThrow()))
            } else {
                emit(NoteImportState.Failed(createResult.exceptionOrNull() ?: Exception("Import creation failed")))
            }
        } catch (e: Exception) {
            emit(NoteImportState.Failed(e))
        }
    }

    private fun calculateWordCount(text: String): Int {
        return ReadingTimeCalculator.calculateWordCount(text)
    }

    private fun calculateReadingTime(wordCount: Int): String {
        return ReadingTimeCalculator.formatReadingTime(wordCount)
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        val name = it.getString(nameIndex)
                        return name.substringBeforeLast(".")
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}

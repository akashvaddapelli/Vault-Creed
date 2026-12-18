package com.example.ui.vault.email

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.*
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultSensitiveDataMigrator
import com.example.data.storage.impl.*
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.email.EmailImportService
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import com.example.security.SessionManager
import com.example.ui.vault.BoundedImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class EmailSortOption(val displayName: String) {
    ACCOUNT_NAME_AZ("Account Name A-Z"),
    ACCOUNT_NAME_ZA("Account Name Z-A"),
    EMAIL_AZ("Email Address A-Z"),
    PROVIDER("Provider Name"),
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    ATTACHMENT_COUNT("Attachment Count")
}

enum class EmailFilterOption(val displayName: String) {
    ALL("All Accounts"),
    FAVORITES("Favorites"),
    PINNED("Pinned"),
    GMAIL("Gmail"),
    OUTLOOK("Outlook"),
    PROTONMAIL("ProtonMail"),
    HAS_ATTACHMENTS("With Attachments"),
    HAS_BACKUP_CODES("With Backup Codes")
}

data class EmailVaultStatistics(
    val totalAccounts: Int = 0,
    val totalAttachments: Int = 0,
    val totalAttachmentSizeBytes: Long = 0L,
    val favoritesCount: Int = 0,
    val pinnedCount: Int = 0,
    val providerDistribution: Map<String, Int> = emptyMap(),
    val largestAttachments: List<EmailAttachment> = emptyList()
)

data class EmailDecryptedSummary(
    val emailAddress: String = "",
    val recoveryEmail: String = "",
    val provider: String = "Generic IMAP/SMTP",
    val attachmentCount: Int = 0,
    val hasBackupCodes: Boolean = false,
    val notes: String = ""
)

class EmailVaultViewModel(
    val emailImportService: EmailImportService,
    val storageRepository: StorageRepository,
    val vaultDao: VaultDao,
    val metadataService: MetadataService,
    val storageService: StorageService,
    val trashService: TrashService,
    val exportService: ExportService,
    val encryptionService: EncryptionService,
    val integrityService: IntegrityService,
    val auditLogService: AuditLogService? = null,
    val sessionManager: SessionManager? = null,
    val securityPreferences: SecurityPreferences? = null,
    private val imageDecoder: (ByteArray, Int) -> BoundedImageDecoder.DecodeResult = { bytes, maxDim ->
        BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(EmailSortOption.ACCOUNT_NAME_AZ)
    val sortOption = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(EmailFilterOption.ALL)
    val filterOption = _filterOption.asStateFlow()

    private val _selectedEmailId = MutableStateFlow<String?>(null)
    val selectedEmailId = _selectedEmailId.asStateFlow()

    private val _activeEmailContent = MutableStateFlow<EmailContentPayload?>(null)
    val activeEmailContent = _activeEmailContent.asStateFlow()

    private val _activeAttachmentState = MutableStateFlow<AttachmentViewerState?>(null)
    val activeAttachmentState = _activeAttachmentState.asStateFlow()

    private val _statistics = MutableStateFlow(EmailVaultStatistics())
    val statistics = _statistics.asStateFlow()

    private val _isTrashMode = MutableStateFlow(false)
    val isTrashMode = _isTrashMode.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _decryptedSummaries = MutableStateFlow<Map<String, EmailDecryptedSummary>>(emptyMap())
    val decryptedSummaries = _decryptedSummaries.asStateFlow()

    private var attachmentLoadJob: Job? = null
    @Volatile
    private var activeAttachmentGeneration: Long = 0L

    private fun isSessionUnlocked(): Boolean =
        sessionManager == null || (sessionManager.isApplicationSessionActive.value && sessionManager.isVaultSessionActive.value)

    init {
        if (sessionManager != null) {
            combine(
                sessionManager.isApplicationSessionActive,
                sessionManager.isVaultSessionActive
            ) { appActive, vaultActive -> appActive && vaultActive }
                .distinctUntilChanged()
                .onEach { active ->
                    if (!active) {
                        dismissAttachmentViewer()
                        purgeActiveEmailContent()
                    } else {
                        viewModelScope.launch(ioDispatcher) {
                            runCatching {
                                VaultSensitiveDataMigrator.migrateLegacyPlaintextRowsIfNeeded(
                                    vaultDao = vaultDao,
                                    encryptionService = encryptionService,
                                    storageRepository = storageRepository
                                )
                            }
                            refreshDecryptedSummaries(storageRepository.observeItemsByCategory(VaultCategoryType.EMAILS).first())
                        }
                    }
                }
                .launchIn(viewModelScope)
        }
    }

    // Observed items from metadata index layer + in-memory decrypted summaries while unlocked
    val emails: StateFlow<List<BaseVaultItem>> = combine(
        storageRepository.observeItemsByCategory(VaultCategoryType.EMAILS),
        _decryptedSummaries,
        _searchQuery,
        _sortOption,
        _filterOption,
        _isTrashMode
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        val rawItems = args[0] as List<BaseVaultItem>
        @Suppress("UNCHECKED_CAST")
        val summaries = args[1] as Map<String, EmailDecryptedSummary>
        val query = args[2] as String
        val sort = args[3] as EmailSortOption
        val filter = args[4] as EmailFilterOption
        val isTrash = args[5] as Boolean

        val statusFilter = if (isTrash) VaultItemStatus.TRASHED else VaultItemStatus.ACTIVE
        var filtered = rawItems.filter { it.status == statusFilter }

        // In-memory Search (metadata + decrypted email fields)
        if (query.isNotBlank()) {
            filtered = filtered.filter { item ->
                val summary = summaries[item.id]
                item.matchesMetadataQuery(query) ||
                    (summary != null && (
                        summary.emailAddress.contains(query, ignoreCase = true) ||
                            summary.recoveryEmail.contains(query, ignoreCase = true) ||
                            summary.provider.contains(query, ignoreCase = true) ||
                            summary.notes.contains(query, ignoreCase = true)
                        ))
            }
        }

        // Apply Filter presets
        filtered = when (filter) {
            EmailFilterOption.ALL -> filtered
            EmailFilterOption.FAVORITES -> filtered.filter { it.isFavorite }
            EmailFilterOption.PINNED -> filtered.filter { it.isPinned }
            EmailFilterOption.GMAIL -> filtered.filter { item ->
                val prov = summaries[item.id]?.provider.orEmpty()
                prov.contains("gmail", ignoreCase = true) ||
                    prov.contains("google", ignoreCase = true) ||
                    item.title.contains("gmail", ignoreCase = true) ||
                    item.displayName.contains("gmail", ignoreCase = true)
            }
            EmailFilterOption.OUTLOOK -> filtered.filter { item ->
                val prov = summaries[item.id]?.provider.orEmpty()
                prov.contains("outlook", ignoreCase = true) ||
                    prov.contains("microsoft", ignoreCase = true) ||
                    item.title.contains("outlook", ignoreCase = true) ||
                    item.displayName.contains("outlook", ignoreCase = true)
            }
            EmailFilterOption.PROTONMAIL -> filtered.filter { item ->
                val prov = summaries[item.id]?.provider.orEmpty()
                prov.contains("proton", ignoreCase = true) ||
                    item.title.contains("proton", ignoreCase = true) ||
                    item.displayName.contains("proton", ignoreCase = true)
            }
            EmailFilterOption.HAS_ATTACHMENTS -> filtered.filter { item ->
                (summaries[item.id]?.attachmentCount ?: 0) > 0 || item.sizeBytes > 0
            }
            EmailFilterOption.HAS_BACKUP_CODES -> filtered.filter { item ->
                summaries[item.id]?.hasBackupCodes == true
            }
        }

        // Apply Sorting
        filtered = when (sort) {
            EmailSortOption.ACCOUNT_NAME_AZ -> filtered.sortedBy { it.title.lowercase() }
            EmailSortOption.ACCOUNT_NAME_ZA -> filtered.sortedByDescending { it.title.lowercase() }
            EmailSortOption.EMAIL_AZ -> filtered.sortedBy {
                summaries[it.id]?.emailAddress?.ifBlank { it.title }?.lowercase() ?: it.title.lowercase()
            }
            EmailSortOption.PROVIDER -> filtered.sortedBy {
                summaries[it.id]?.provider?.lowercase() ?: it.title.lowercase()
            }
            EmailSortOption.NEWEST -> filtered.sortedByDescending { it.modifiedAt }
            EmailSortOption.OLDEST -> filtered.sortedBy { it.modifiedAt }
            EmailSortOption.ATTACHMENT_COUNT -> filtered.sortedByDescending {
                summaries[it.id]?.attachmentCount ?: 0
            }
        }

        // Put pinned elements first
        filtered.sortedWith(compareByDescending<BaseVaultItem> { it.isPinned }.thenByDescending { it.modifiedAt })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch(ioDispatcher) {
            runCatching {
                trashService.applyRetentionPolicy(
                    com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                )
            }
            runCatching {
                VaultSensitiveDataMigrator.migrateLegacyPlaintextRowsIfNeeded(
                    vaultDao = vaultDao,
                    encryptionService = encryptionService,
                    storageRepository = storageRepository
                )
            }
            storageRepository.observeItemsByCategory(VaultCategoryType.EMAILS).collect { rawList ->
                if (isSessionUnlocked()) {
                    refreshDecryptedSummaries(rawList)
                } else {
                    _decryptedSummaries.value = emptyMap()
                }
            }
        }
        viewModelScope.launch(defaultDispatcher) {
            emails.collect { list ->
                calculateStats(list)
            }
        }
    }

    private suspend fun refreshDecryptedSummaries(items: List<BaseVaultItem>) {
        if (!isSessionUnlocked()) {
            _decryptedSummaries.value = emptyMap()
            return
        }
        val metaImpl = metadataService as? MetadataServiceImpl
        val map = LinkedHashMap<String, EmailDecryptedSummary>(items.size)
        for (item in items) {
            if (!isSessionUnlocked()) {
                _decryptedSummaries.value = emptyMap()
                return
            }
            val metaPayload = runCatching {
                metaImpl?.getPayload(item.id)?.getOrNull() as? VaultItemPayload.Email
            }.getOrNull()
            val bytesRes = runCatching { storageRepository.getItemRawBytes(item.id) }.getOrNull()
            val encContent = if (bytesRes != null && bytesRes.isSuccess) {
                val bytes = bytesRes.getOrThrow()
                try {
                    EmailContentPayload.fromJsonString(String(bytes, Charsets.UTF_8))
                } catch (_: Exception) {
                    null
                } finally {
                    bytes.fill(0)
                }
            } else {
                null
            }
            if (encContent != null || metaPayload != null) {
                map[item.id] = EmailDecryptedSummary(
                    emailAddress = encContent?.emailAddress?.ifBlank { metaPayload?.emailAddress.orEmpty() }
                        ?: metaPayload?.emailAddress.orEmpty(),
                    recoveryEmail = encContent?.recoveryEmail?.ifBlank { metaPayload?.recoveryEmail.orEmpty() }
                        ?: metaPayload?.recoveryEmail.orEmpty(),
                    provider = encContent?.provider?.ifBlank { metaPayload?.provider.orEmpty() }
                        ?: metaPayload?.provider
                        ?: "Generic IMAP/SMTP",
                    attachmentCount = encContent?.attachments?.size ?: (metaPayload?.threadCount ?: 0),
                    hasBackupCodes = encContent?.backupCodes?.isNotEmpty() == true,
                    notes = encContent?.notes.orEmpty()
                )
            }
        }
        if (isSessionUnlocked()) {
            _decryptedSummaries.value = map
        } else {
            _decryptedSummaries.value = emptyMap()
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: EmailSortOption) {
        _sortOption.value = option
    }

    fun setFilterOption(option: EmailFilterOption) {
        _filterOption.value = option
    }

    fun setTrashMode(enabled: Boolean) {
        _isTrashMode.value = enabled
    }

    // Ephemeral Decryption of Selected Email Account Credentials
    fun selectEmail(emailId: String?) {
        if (emailId != _selectedEmailId.value) {
            dismissAttachmentViewer()
        }
        _selectedEmailId.value = emailId
        if (emailId == null) {
            purgeActiveEmailContent()
            return
        }

        viewModelScope.launch(ioDispatcher) {
            _isLoading.value = true
            try {
                val result = storageRepository.getItemRawBytes(emailId)
                if (result.isSuccess) {
                    val bytes = result.getOrThrow()
                    val jsonStr = String(bytes, Charsets.UTF_8)
                    bytes.fill(0) // Wipe buffer

                    val payload = EmailContentPayload.fromJsonString(jsonStr)
                    _activeEmailContent.value = payload

                    auditLogService?.logEvent(
                        eventType = AuditEventType.EMAIL_VIEWED,
                        description = "Decrypted email account credentials for ID: $emailId",
                        severity = AuditLogSeverity.INFO
                    )
                } else {
                    _activeEmailContent.value = null
                }
            } catch (e: Exception) {
                _activeEmailContent.value = null
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun purgeActiveEmailContent() {
        dismissAttachmentViewer()
        _activeEmailContent.value = null
        _decryptedSummaries.value = emptyMap()
    }

    // Save or update active email record
    fun saveEmailAccount(
        displayName: String,
        emailAddress: String,
        provider: String,
        recoveryEmail: String,
        recoveryPhone: String,
        backupCodes: List<String>,
        securityQuestions: List<com.example.data.vault.email.model.SecurityQuestionAnswer>,
        website: String,
        notes: String,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>
    ) {
        viewModelScope.launch(ioDispatcher) {
            _isLoading.value = true
            val currentId = _selectedEmailId.value
            val currentPayload = _activeEmailContent.value

            val emailPayload = EmailContentPayload(
                emailAddress = emailAddress,
                displayName = displayName,
                provider = provider,
                recoveryEmail = recoveryEmail,
                recoveryPhone = recoveryPhone,
                backupCodes = backupCodes,
                securityQuestions = securityQuestions,
                website = website,
                notes = notes,
                attachments = currentPayload?.attachments ?: emptyList()
            )

            val result = if (currentId == null) {
                emailImportService.createEmailAccount(
                    displayName = displayName,
                    contentPayload = emailPayload,
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    tags = tags
                )
            } else {
                emailImportService.updateEmailAccount(
                    itemId = currentId,
                    displayName = displayName,
                    contentPayload = emailPayload,
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    tags = tags
                )
            }

            if (result.isSuccess) {
                val savedItem = result.getOrThrow()
                selectEmail(savedItem.id)
            }
            _isLoading.value = false
        }
    }

    // Encrypted Attachment Management
    fun addAttachmentToEmail(uri: Uri, filename: String) {
        val emailId = _selectedEmailId.value ?: return
        viewModelScope.launch(ioDispatcher) {
            _isLoading.value = true
            val result = emailImportService.addAttachment(emailId, uri, filename)
            if (result.isSuccess) {
                selectEmail(emailId) // Refresh decrypted payload
            }
            _isLoading.value = false
        }
    }

    fun deleteAttachmentFromEmail(attachmentId: String) {
        val emailId = _selectedEmailId.value ?: return
        if (_activeAttachmentState.value?.attachment?.id == attachmentId) {
            dismissAttachmentViewer()
        }
        viewModelScope.launch(ioDispatcher) {
            _isLoading.value = true
            val result = emailImportService.deleteAttachment(emailId, attachmentId)
            if (result.isSuccess) {
                selectEmail(emailId) // Refresh decrypted payload
            }
            _isLoading.value = false
        }
    }

    fun openAttachment(attachment: EmailAttachment) {
        activeAttachmentGeneration++
        attachmentLoadJob?.cancel()
        attachmentLoadJob = null

        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            _activeAttachmentState.value = AttachmentViewerState.Error(
                attachment = attachment,
                message = "Vault session is locked or inactive."
            )
            return
        }

        val currentPayload = _activeEmailContent.value
        val currentEmailId = _selectedEmailId.value
        if (currentPayload == null || currentEmailId == null || currentPayload.attachments.none { it.id == attachment.id }) {
            _activeAttachmentState.value = AttachmentViewerState.Error(
                attachment = attachment,
                message = "Access denied: Attachment is not associated with the currently open email account."
            )
            return
        }

        _activeAttachmentState.value = AttachmentViewerState.Loading(attachment)

        val format = determineAttachmentFormat(attachment)
        if (format == SupportedAttachmentFormat.UNSUPPORTED) {
            _activeAttachmentState.value = AttachmentViewerState.UnsupportedFormat(
                attachment = attachment,
                reason = "Preview for format '${attachment.mimeType}' (${attachment.filename.substringAfterLast('.', "")}) is restricted in-memory."
            )
            return
        }

        val generation = activeAttachmentGeneration
        val startingVaultSessionId = sessionManager?.getVaultSessionId()

        attachmentLoadJob = viewModelScope.launch(ioDispatcher) {
            fun isSessionLocked(): Boolean =
                sessionManager != null && (
                    !sessionManager.isApplicationSessionActive.value ||
                        !sessionManager.isVaultSessionActive.value ||
                        sessionManager.getVaultSessionId() != startingVaultSessionId
                    )

            fun isStale(): Boolean =
                !isActive || generation != activeAttachmentGeneration || _selectedEmailId.value != currentEmailId || isSessionLocked()

            var decodedBitmap: Bitmap? = null
            try {
                val attachmentLookupId = attachment.encryptedFileRef.ifBlank { attachment.id }
                val result = storageRepository.getItemRawBytes(attachmentLookupId)

                if (isStale()) {
                    if (result.isSuccess) {
                        result.getOrThrow().fill(0)
                    }
                    if (generation == activeAttachmentGeneration && isSessionLocked()) {
                        dismissAttachmentViewer()
                    }
                    return@launch
                }

                if (result.isSuccess) {
                    val bytes = result.getOrThrow()
                    val candidateState: AttachmentViewerState? = try {
                        if (isStale()) {
                            null
                        } else {
                            when (format) {
                                SupportedAttachmentFormat.TEXT -> {
                                    val isTruncated = bytes.size > MAX_PREVIEW_TEXT_BYTES
                                    val bytesToDecode = if (isTruncated) bytes.copyOf(MAX_PREVIEW_TEXT_BYTES) else bytes
                                    val textContent = try {
                                        String(bytesToDecode, Charsets.UTF_8)
                                    } catch (_: Exception) {
                                        String(bytesToDecode, Charsets.ISO_8859_1)
                                    } finally {
                                        if (isTruncated) {
                                            bytesToDecode.fill(0)
                                        }
                                    }
                                    AttachmentViewerState.TextPreview(
                                        attachment = attachment,
                                        textContent = textContent,
                                        isTruncated = isTruncated
                                    )
                                }
                                SupportedAttachmentFormat.IMAGE -> {
                                    when (val decodeResult = imageDecoder(bytes, BoundedImageDecoder.DEFAULT_MAX_DIMENSION_PX)) {
                                        is BoundedImageDecoder.DecodeResult.Success -> {
                                            decodedBitmap = decodeResult.bitmap
                                            AttachmentViewerState.ImagePreview(
                                                attachment = attachment,
                                                bitmap = decodeResult.bitmap
                                            )
                                        }
                                        is BoundedImageDecoder.DecodeResult.OutOfMemory -> {
                                            AttachmentViewerState.Error(
                                                attachment = attachment,
                                                message = decodeResult.message
                                            )
                                        }
                                        is BoundedImageDecoder.DecodeResult.InvalidOrCorrupt -> {
                                            AttachmentViewerState.Error(
                                                attachment = attachment,
                                                message = "Failed to decode image data."
                                            )
                                        }
                                    }
                                }
                                SupportedAttachmentFormat.UNSUPPORTED -> {
                                    AttachmentViewerState.UnsupportedFormat(
                                        attachment = attachment,
                                        reason = "Preview for format '${attachment.mimeType}' is restricted in-memory."
                                    )
                                }
                            }
                        }
                    } finally {
                        bytes.fill(0)
                    }

                    if (isStale() || candidateState == null) {
                        decodedBitmap?.let { bmp ->
                            runCatching {
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                        }
                        decodedBitmap = null
                        if (generation == activeAttachmentGeneration && isSessionLocked()) {
                            dismissAttachmentViewer()
                        }
                        return@launch
                    }

                    _activeAttachmentState.value = candidateState
                    if (candidateState is AttachmentViewerState.TextPreview || candidateState is AttachmentViewerState.ImagePreview) {
                        auditLogService?.logEvent(
                            eventType = AuditEventType.EMAIL_ATTACHMENT_OPENED,
                            description = "Opened encrypted attachment: ${attachment.filename}",
                            severity = AuditLogSeverity.INFO
                        )
                    }
                } else {
                    if (!isStale()) {
                        _activeAttachmentState.value = AttachmentViewerState.Error(
                            attachment = attachment,
                            message = "Could not retrieve attachment data: ${result.exceptionOrNull()?.message ?: "Item not found"}"
                        )
                    }
                }
            } catch (e: CancellationException) {
                decodedBitmap?.let { bmp -> runCatching { if (!bmp.isRecycled) bmp.recycle() } }
                throw e
            } catch (_: OutOfMemoryError) {
                decodedBitmap?.let { bmp -> runCatching { if (!bmp.isRecycled) bmp.recycle() } }
                if (generation == activeAttachmentGeneration && !isStale()) {
                    _activeAttachmentState.value = AttachmentViewerState.Error(
                        attachment = attachment,
                        message = "Image is too large to display safely in memory."
                    )
                }
            } catch (e: Exception) {
                decodedBitmap?.let { bmp -> runCatching { if (!bmp.isRecycled) bmp.recycle() } }
                if (generation == activeAttachmentGeneration && !isStale()) {
                    _activeAttachmentState.value = AttachmentViewerState.Error(
                        attachment = attachment,
                        message = "Error loading attachment: ${e.message ?: "Unknown error"}"
                    )
                }
            }
        }
    }

    fun dismissAttachmentViewer() {
        activeAttachmentGeneration++
        attachmentLoadJob?.cancel()
        attachmentLoadJob = null
        val currentState = _activeAttachmentState.value
        if (currentState is AttachmentViewerState.ImagePreview) {
            try {
                if (!currentState.bitmap.isRecycled) {
                    currentState.bitmap.recycle()
                }
            } catch (_: Exception) {}
        }
        _activeAttachmentState.value = null
    }

    fun toggleFavorite(item: BaseVaultItem) {
        viewModelScope.launch(ioDispatcher) {
            metadataService.updateMetadata(item.id) {
                it.copy(isFavorite = !it.isFavorite)
            }
        }
    }

    fun togglePin(item: BaseVaultItem) {
        viewModelScope.launch(ioDispatcher) {
            metadataService.updateMetadata(item.id) {
                it.copy(isPinned = !it.isPinned)
            }
        }
    }

    fun moveEmailToTrash(emailId: String) {
        viewModelScope.launch(ioDispatcher) {
            storageRepository.deleteItem(emailId)
            auditLogService?.logEvent(
                eventType = AuditEventType.EMAIL_CREATED, // Approximate event
                description = "Moved email credentials ID: $emailId to Secure Trash",
                severity = AuditLogSeverity.INFO
            )
            if (_selectedEmailId.value == emailId) {
                selectEmail(null)
            }
        }
    }

    fun restoreEmailFromTrash(emailId: String) {
        viewModelScope.launch(ioDispatcher) {
            trashService.restoreFromTrash(emailId)
            auditLogService?.logEvent(
                eventType = AuditEventType.EMAIL_RESTORED,
                description = "Restored email ID: $emailId from Trash",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun deleteEmailPermanently(emailId: String) {
        viewModelScope.launch(ioDispatcher) {
            // Read email payload first to delete all attachments
            val bytesRes = storageRepository.getItemRawBytes(emailId)
            if (bytesRes.isSuccess) {
                val bytes = bytesRes.getOrThrow()
                val json = EmailContentPayload.fromJsonString(String(bytes))
                bytes.fill(0)
                json.attachments.forEach { attach ->
                    trashService.permanentlyDelete(attach.id)
                    if (attach.encryptedFileRef.isNotBlank() && attach.encryptedFileRef != attach.id) {
                        storageService.deletePayload(attach.encryptedFileRef)
                    }
                }
            }
            trashService.permanentlyDelete(emailId)
            auditLogService?.logEvent(
                eventType = AuditEventType.EMAIL_RECOVERY_UPDATED, // Approximate event
                description = "Permanently deleted email account and all attachments: $emailId",
                severity = AuditLogSeverity.WARNING
            )
            if (_selectedEmailId.value == emailId) {
                selectEmail(null)
            }
        }
    }

    private fun calculateStats(list: List<BaseVaultItem>) {
        if (list.isEmpty()) {
            _statistics.value = EmailVaultStatistics()
            return
        }

        viewModelScope.launch(ioDispatcher) {
            var totalAccounts = 0
            var totalAttachmentsCount = 0
            var totalSizeBytes = 0L
            var favorites = 0
            var pinned = 0
            val providerMap = mutableMapOf<String, Int>()
            val largestAttachmentsList = mutableListOf<EmailAttachment>()

            list.forEach { item ->
                totalAccounts++
                if (item.isFavorite) favorites++
                if (item.isPinned) pinned++

                val payloadResult = storageRepository.getItemPayload(item.id)
                if (payloadResult.isSuccess) {
                    val payload = payloadResult.getOrThrow() as? VaultItemPayload.Email
                    if (payload != null) {
                        val provName = payload.provider.ifBlank { "Generic IMAP/SMTP" }
                        providerMap[provName] = providerMap.getOrDefault(provName, 0) + 1

                        // Fetch real encrypted payload details
                        val bytesResult = storageRepository.getItemRawBytes(item.id)
                        if (bytesResult.isSuccess) {
                            val bytes = bytesResult.getOrThrow()
                            val parsedPayload = EmailContentPayload.fromJsonString(String(bytes, Charsets.UTF_8))
                            bytes.fill(0) // Secure wipe

                            totalAttachmentsCount += parsedPayload.attachments.size
                            parsedPayload.attachments.forEach { attachment ->
                                totalSizeBytes += attachment.sizeBytes
                                largestAttachmentsList.add(attachment)
                            }
                        }
                    }
                }
            }

            largestAttachmentsList.sortByDescending { it.sizeBytes }

            _statistics.value = EmailVaultStatistics(
                totalAccounts = totalAccounts,
                totalAttachments = totalAttachmentsCount,
                totalAttachmentSizeBytes = totalSizeBytes,
                favoritesCount = favorites,
                pinnedCount = pinned,
                providerDistribution = providerMap,
                largestAttachments = largestAttachmentsList.take(5)
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        purgeActiveEmailContent()
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val vaultDao = db.vaultDao()
            val auditDao = db.auditLogDao()

            val encryptionService: EncryptionService = EncryptionServiceImpl()
            val storageService: StorageService = StorageServiceImpl(context.applicationContext)
            val metadataService: MetadataService = MetadataServiceImpl(vaultDao, encryptionService)
            val integrityService: IntegrityService = IntegrityServiceImpl(storageService, metadataService)
            val appContext = context.applicationContext
            val syncCoordinator = com.example.data.webvault.WebVaultSyncCoordinator.getInstance(appContext)
            val trashService: TrashService = TrashServiceImpl(
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                syncListener = syncCoordinator.asTrashSyncListener()
            )
            val auditLogService: AuditLogService = AuditLogServiceImpl(auditDao)
            val exportService: ExportService = ExportServiceImpl(appContext, storageService, encryptionService, metadataService)

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService,
                onItemSaved = { item -> syncCoordinator.enqueueUpload(item.id) }
            )

            val emailImportService: EmailImportService = EmailImportServiceImpl(
                context = context.applicationContext,
                storageRepository = storageRepository,
                metadataService = metadataService,
                auditLogService = auditLogService
            )

            val sessionManager = SessionManager.getInstance(context.applicationContext)
            val securityPreferences = SecurityPreferences(context.applicationContext)

            return EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = storageRepository,
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager,
                securityPreferences = securityPreferences
            ) as T
        }
    }
}

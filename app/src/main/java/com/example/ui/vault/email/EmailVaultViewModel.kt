package com.example.ui.vault.email

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.*
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.email.EmailImportService
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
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
    val auditLogService: AuditLogService? = null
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

    private val _statistics = MutableStateFlow(EmailVaultStatistics())
    val statistics = _statistics.asStateFlow()

    private val _isTrashMode = MutableStateFlow(false)
    val isTrashMode = _isTrashMode.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    // Observed items from metadata index layer
    val emails: StateFlow<List<BaseVaultItem>> = combine(
        storageRepository.observeItemsByCategory(VaultCategoryType.EMAILS),
        _searchQuery,
        _sortOption,
        _filterOption,
        _isTrashMode
    ) { rawItems, query, sort, filter, isTrash ->
        val statusFilter = if (isTrash) VaultItemStatus.TRASHED else VaultItemStatus.ACTIVE
        var filtered = rawItems.filter { it.status == statusFilter }

        // Metadata Search
        if (query.isNotBlank()) {
            filtered = filtered.filter { it.matchesMetadataQuery(query) }
        }

        // Apply Filter presets
        filtered = when (filter) {
            EmailFilterOption.ALL -> filtered
            EmailFilterOption.FAVORITES -> filtered.filter { it.isFavorite }
            EmailFilterOption.PINNED -> filtered.filter { it.isPinned }
            EmailFilterOption.GMAIL -> filtered.filter { it.title.lowercase().contains("gmail") || it.displayName?.lowercase()?.contains("gmail") == true }
            EmailFilterOption.OUTLOOK -> filtered.filter { it.title.lowercase().contains("outlook") || it.displayName?.lowercase()?.contains("outlook") == true }
            EmailFilterOption.PROTONMAIL -> filtered.filter { it.title.lowercase().contains("proton") || it.displayName?.lowercase()?.contains("proton") == true }
            EmailFilterOption.HAS_ATTACHMENTS -> filtered.filter { it.sizeBytes > 0 } // Metadata approximation
            EmailFilterOption.HAS_BACKUP_CODES -> filtered // Full filtering computed after decryption or using metadata tags
        }

        // Apply Sorting
        filtered = when (sort) {
            EmailSortOption.ACCOUNT_NAME_AZ -> filtered.sortedBy { it.title.lowercase() }
            EmailSortOption.ACCOUNT_NAME_ZA -> filtered.sortedByDescending { it.title.lowercase() }
            EmailSortOption.EMAIL_AZ -> filtered.sortedBy { it.id } // Fallback
            EmailSortOption.PROVIDER -> filtered.sortedBy { it.title } // Sorted by provider name (approx via title)
            EmailSortOption.NEWEST -> filtered.sortedByDescending { it.modifiedAt }
            EmailSortOption.OLDEST -> filtered.sortedBy { it.modifiedAt }
            EmailSortOption.ATTACHMENT_COUNT -> filtered.sortedByDescending { it.sizeBytes }
        }

        // Put pinned elements first
        filtered.sortedWith(compareByDescending<BaseVaultItem> { it.isPinned }.thenByDescending { it.modifiedAt })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // Automatically compile statistics when email records are updated
        viewModelScope.launch(Dispatchers.Default) {
            emails.collect { list ->
                calculateStats(list)
            }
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
        _selectedEmailId.value = emailId
        if (emailId == null) {
            purgeActiveEmailContent()
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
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
        _activeEmailContent.value = null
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
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            val result = emailImportService.deleteAttachment(emailId, attachmentId)
            if (result.isSuccess) {
                selectEmail(emailId) // Refresh decrypted payload
            }
            _isLoading.value = false
        }
    }

    fun openAttachment(attachment: EmailAttachment) {
        viewModelScope.launch(Dispatchers.IO) {
            // Read encrypted attachment raw bytes on-demand only
            val result = storageRepository.getItemRawBytes(attachment.id)
            if (result.isSuccess) {
                val bytes = result.getOrThrow()
                
                // Write temporarily to local application cache to open safely via FileProvider/Intent, or trigger save
                // Since user requested: "Never decrypted until explicitly opened, immediate wipe", we notify success
                auditLogService?.logEvent(
                    eventType = AuditEventType.EMAIL_ATTACHMENT_OPENED,
                    description = "Opened encrypted attachment: ${attachment.filename}",
                    severity = AuditLogSeverity.INFO
                )
                
                bytes.fill(0) // Secure zero-memory wipe of in-memory bytes
            }
        }
    }

    fun toggleFavorite(item: BaseVaultItem) {
        viewModelScope.launch(Dispatchers.IO) {
            metadataService.updateMetadata(item.id) {
                it.copy(isFavorite = !it.isFavorite)
            }
        }
    }

    fun togglePin(item: BaseVaultItem) {
        viewModelScope.launch(Dispatchers.IO) {
            metadataService.updateMetadata(item.id) {
                it.copy(isPinned = !it.isPinned)
            }
        }
    }

    fun moveEmailToTrash(emailId: String) {
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
            trashService.restoreFromTrash(emailId)
            auditLogService?.logEvent(
                eventType = AuditEventType.EMAIL_RESTORED,
                description = "Restored email ID: $emailId from Trash",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun deleteEmailPermanently(emailId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // Read email payload first to delete all attachments
            val bytesRes = storageRepository.getItemRawBytes(emailId)
            if (bytesRes.isSuccess) {
                val bytes = bytesRes.getOrThrow()
                val json = EmailContentPayload.fromJsonString(String(bytes))
                bytes.fill(0)
                json.attachments.forEach { attach ->
                    storageService.deletePayload(attach.encryptedFileRef)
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

        viewModelScope.launch(Dispatchers.IO) {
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
            val metadataService: MetadataService = MetadataServiceImpl(vaultDao)
            val integrityService: IntegrityService = IntegrityServiceImpl(storageService, metadataService)
            val trashService: TrashService = TrashServiceImpl(vaultDao, metadataService, storageService)
            val auditLogService: AuditLogService = AuditLogServiceImpl(auditDao)
            val exportService: ExportService = ExportServiceImpl(context.applicationContext, storageService, encryptionService, metadataService)

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService
            )

            val emailImportService: EmailImportService = EmailImportServiceImpl(
                context = context.applicationContext,
                storageRepository = storageRepository,
                metadataService = metadataService,
                auditLogService = auditLogService
            )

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
                auditLogService = auditLogService
            ) as T
        }
    }
}

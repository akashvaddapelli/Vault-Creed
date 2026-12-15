package com.example.ui.vault.document

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.BaseVaultItem
import com.example.data.model.DocumentType
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.model.VaultTag
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.ExportService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.ExportDestination
import com.example.data.storage.model.ExportDestinationMode
import com.example.data.vault.document.DocumentImportService
import com.example.data.vault.document.DocumentImportServiceImpl
import com.example.data.vault.document.model.BatchDocumentImportProgress
import com.example.security.SessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

enum class DocumentSortOption(val displayName: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    NAME_AZ("Name A-Z"),
    NAME_ZA("Name Z-A"),
    SIZE("File Size"),
    EXTENSION("Extension"),
    FAVORITES("Favorites First")
}

enum class DocumentFilterOption(val displayName: String) {
    ALL("All"),
    PDF("PDF"),
    OFFICE("Office"),
    TEXT("Text"),
    ARCHIVES("Archives"),
    APK("APK"),
    JSON_XML("JSON/XML"),
    FAVORITES("Favorites"),
    LARGE_FILES("Large Files (>10MB)"),
    RECENTLY_IMPORTED("Recently Added")
}

enum class DocumentTabMode {
    ACTIVE_VAULT,
    SECURE_TRASH
}

enum class DocumentConfirmationType {
    MOVE_TO_TRASH,
    PERMANENT_DELETE,
    RESTORE
}

data class DocumentVaultStatistics(
    val totalCount: Int,
    val totalSizeBytes: Long,
    val pdfCount: Int,
    val officeCount: Int,
    val textCount: Int,
    val archiveCount: Int,
    val apkCount: Int,
    val favoritesCount: Int,
    val pinnedCount: Int,
    val recentlyAddedCount: Int,
    val largestDocuments: List<VaultItemPayload.Document>,
    val averageSizeBytes: Long
)

class DocumentVaultViewModel(
    val documentImportService: DocumentImportService,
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
    private val previewTempCacheDir: File? = null
) : ViewModel() {

    private val _tabMode = MutableStateFlow(DocumentTabMode.ACTIVE_VAULT)
    val tabMode: StateFlow<DocumentTabMode> = _tabMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(DocumentSortOption.NEWEST)
    val sortOption: StateFlow<DocumentSortOption> = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(DocumentFilterOption.ALL)
    val filterOption: StateFlow<DocumentFilterOption> = _filterOption.asStateFlow()

    private val _selectedCollectionFilter = MutableStateFlow<String?>(null)
    val selectedCollectionFilter: StateFlow<String?> = _selectedCollectionFilter.asStateFlow()

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _confirmationDialog = MutableStateFlow<DocumentConfirmationType?>(null)
    val confirmationDialog: StateFlow<DocumentConfirmationType?> = _confirmationDialog.asStateFlow()

    private val _isGridView = MutableStateFlow(false)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    private val _isStatisticsVisible = MutableStateFlow(false)
    val isStatisticsVisible: StateFlow<Boolean> = _isStatisticsVisible.asStateFlow()

    // Active Viewing Session State
    private val _activeViewingItem = MutableStateFlow<VaultItemPayload.Document?>(null)
    val activeViewingItem: StateFlow<VaultItemPayload.Document?> = _activeViewingItem.asStateFlow()

    private val _decryptedBytesState = MutableStateFlow<ByteArray?>(null)
    val decryptedBytesState: StateFlow<ByteArray?> = _decryptedBytesState.asStateFlow()

    private var decryptedDocumentBytes: ByteArray? = null
    private var viewerLoadJob: Job? = null
    @Volatile
    private var activeViewerGeneration: Long = 0L

    private val _isViewerLoading = MutableStateFlow(false)
    val isViewerLoading: StateFlow<Boolean> = _isViewerLoading.asStateFlow()

    private val _viewerError = MutableStateFlow<String?>(null)
    val viewerError: StateFlow<String?> = _viewerError.asStateFlow()

    private val _importProgress = MutableStateFlow<BatchDocumentImportProgress?>(null)
    val importProgress: StateFlow<BatchDocumentImportProgress?> = _importProgress.asStateFlow()

    init {
        sessionManager?.let { sm ->
            combine(sm.isApplicationSessionActive, sm.isVaultSessionActive) { appActive, vaultActive ->
                appActive && vaultActive
            }
                .onEach { active ->
                    if (!active) {
                        closeDocumentViewer()
                    }
                }
                .launchIn(viewModelScope)
        }
        viewModelScope.launch {
            runCatching {
                trashService.applyRetentionPolicy(
                    com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                )
            }
        }
    }

    private val _allDocumentItems: Flow<List<VaultItemPayload.Document>> = vaultDao.getItemsByCategory(VaultCategoryType.DOCUMENTS.name)
        .map { entities ->
            entities.mapNotNull { entity ->
                if (com.example.data.storage.db.VaultLegacyClassifier.isEmailAttachment(entity)) {
                    null
                } else {
                    val payload = com.example.data.storage.db.VaultEntityMapper.toPayloadDomain(entity)
                    payload as? VaultItemPayload.Document
                }
            }
        }

    val activeDocuments: StateFlow<List<VaultItemPayload.Document>> = _allDocumentItems
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.ACTIVE } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val trashedDocuments: StateFlow<List<VaultItemPayload.Document>> = _allDocumentItems
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.TRASHED } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val documentStatistics: StateFlow<DocumentVaultStatistics> = activeDocuments.map { list ->
        val now = System.currentTimeMillis()
        val sevenDaysMs = 7 * 24 * 60 * 60 * 1000L
        val totalSize = list.sumOf { it.metadata.sizeBytes }
        DocumentVaultStatistics(
            totalCount = list.size,
            totalSizeBytes = totalSize,
            pdfCount = list.count { it.documentType == DocumentType.PDF },
            officeCount = list.count {
                it.documentType in listOf(DocumentType.DOCX, DocumentType.DOC, DocumentType.XLSX, DocumentType.XLS, DocumentType.PPTX, DocumentType.PPT)
            },
            textCount = list.count {
                it.documentType in listOf(DocumentType.TXT, DocumentType.CSV, DocumentType.HTML)
            },
            archiveCount = list.count {
                it.documentType in listOf(DocumentType.ZIP, DocumentType.RAR, DocumentType.SEVEN_ZIP)
            },
            apkCount = list.count { it.documentType == DocumentType.APK },
            favoritesCount = list.count { it.metadata.isFavorite },
            pinnedCount = list.count { it.metadata.isPinned },
            recentlyAddedCount = list.count { (now - it.metadata.createdAt) <= sevenDaysMs },
            largestDocuments = list.sortedByDescending { it.metadata.sizeBytes }.take(3),
            averageSizeBytes = if (list.isNotEmpty()) totalSize / list.size else 0L
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DocumentVaultStatistics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, emptyList(), 0))

    val availableCollections: StateFlow<List<String>> = activeDocuments.map { list ->
        val defaultCollections = listOf("Personal", "Work", "Finance", "Medical", "Education", "Travel", "Legal", "Certificates", "Archived", "Other")
        val customCollections = list.map { it.documentCategory }.filter { it.isNotBlank() }
        (defaultCollections + customCollections).distinct().sorted()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), listOf("Personal", "Work", "Finance", "Medical", "Education", "Travel", "Legal", "Certificates", "Archived", "Other"))

    val filteredDocuments: StateFlow<List<VaultItemPayload.Document>> = combine(
        _allDocumentItems,
        _tabMode,
        _searchQuery,
        _sortOption,
        _filterOption,
        _selectedCollectionFilter
    ) { args: Array<Any?> ->
        @Suppress("UNCHECKED_CAST")
        val allItems = args[0] as List<VaultItemPayload.Document>
        val tab = args[1] as DocumentTabMode
        val query = args[2] as String
        val sort = args[3] as DocumentSortOption
        val filter = args[4] as DocumentFilterOption
        val collectionFilter = args[5] as String?

        val source = if (tab == DocumentTabMode.ACTIVE_VAULT) {
            allItems.filter { it.metadata.status == VaultItemStatus.ACTIVE }
        } else {
            allItems.filter { it.metadata.status == VaultItemStatus.TRASHED }
        }

        // Collection Filter
        var list = if (collectionFilter.isNullOrBlank()) {
            source
        } else {
            source.filter { it.documentCategory.equals(collectionFilter, ignoreCase = true) }
        }

        // Search Filter (Metadata-Only)
        if (query.isNotBlank()) {
            val q = query.lowercase().trim()
            list = list.filter { doc ->
                doc.metadata.displayName.lowercase().contains(q) ||
                doc.extension.lowercase().contains(q) ||
                doc.documentCategory.lowercase().contains(q) ||
                doc.metadata.notes.lowercase().contains(q) ||
                doc.metadata.tags.any { it.name.lowercase().contains(q) }
            }
        }

        // Category Filter
        val now = System.currentTimeMillis()
        val sevenDaysMs = 7 * 24 * 60 * 60 * 1000L

        list = when (filter) {
            DocumentFilterOption.ALL -> list
            DocumentFilterOption.PDF -> list.filter { it.documentType == DocumentType.PDF }
            DocumentFilterOption.OFFICE -> list.filter {
                it.documentType in listOf(
                    DocumentType.DOCX, DocumentType.DOC,
                    DocumentType.XLSX, DocumentType.XLS,
                    DocumentType.PPTX, DocumentType.PPT
                )
            }
            DocumentFilterOption.TEXT -> list.filter {
                it.documentType in listOf(DocumentType.TXT, DocumentType.CSV, DocumentType.HTML)
            }
            DocumentFilterOption.ARCHIVES -> list.filter {
                it.documentType in listOf(DocumentType.ZIP, DocumentType.RAR, DocumentType.SEVEN_ZIP)
            }
            DocumentFilterOption.APK -> list.filter { it.documentType == DocumentType.APK }
            DocumentFilterOption.JSON_XML -> list.filter {
                it.documentType in listOf(DocumentType.JSON, DocumentType.XML)
            }
            DocumentFilterOption.FAVORITES -> list.filter { it.metadata.isFavorite }
            DocumentFilterOption.LARGE_FILES -> list.filter { it.metadata.sizeBytes > 10 * 1024 * 1024 }
            DocumentFilterOption.RECENTLY_IMPORTED -> list.filter { (now - it.metadata.createdAt) <= sevenDaysMs }
        }

        // Sorting: In active vault, pinned items ALWAYS stay at top
        val comparator: Comparator<VaultItemPayload.Document> = when (sort) {
            DocumentSortOption.NEWEST -> compareByDescending { it.metadata.modifiedAt }
            DocumentSortOption.OLDEST -> compareBy { it.metadata.modifiedAt }
            DocumentSortOption.NAME_AZ -> compareBy { it.metadata.displayName.lowercase() }
            DocumentSortOption.NAME_ZA -> compareByDescending { it.metadata.displayName.lowercase() }
            DocumentSortOption.SIZE -> compareByDescending { it.metadata.sizeBytes }
            DocumentSortOption.EXTENSION -> compareBy { it.extension.lowercase() }
            DocumentSortOption.FAVORITES -> compareByDescending<VaultItemPayload.Document> { it.metadata.isFavorite }
                .thenByDescending { it.metadata.modifiedAt }
        }

        if (tab == DocumentTabMode.ACTIVE_VAULT) {
            list.sortedWith(
                compareByDescending<VaultItemPayload.Document> { it.metadata.isPinned }
                    .then(comparator)
            )
        } else {
            list.sortedWith(comparator)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setTabMode(mode: DocumentTabMode) {
        _tabMode.value = mode
        clearSelection()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: DocumentSortOption) {
        _sortOption.value = option
    }

    fun setFilterOption(option: DocumentFilterOption) {
        _filterOption.value = option
    }

    fun setCollectionFilter(collectionName: String?) {
        _selectedCollectionFilter.value = collectionName
    }

    fun toggleGridView(isGrid: Boolean) {
        _isGridView.value = isGrid
    }

    fun showStatisticsDialog() {
        _isStatisticsVisible.value = true
        viewModelScope.launch(Dispatchers.IO) {
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_STATISTICS_VIEWED,
                description = "Opened Document Vault Statistics Dashboard",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun hideStatisticsDialog() {
        _isStatisticsVisible.value = false
    }

    fun toggleSelection(itemId: String) {
        val current = _selectedItemIds.value.toMutableSet()
        if (current.contains(itemId)) {
            current.remove(itemId)
        } else {
            current.add(itemId)
        }
        _selectedItemIds.value = current
        _isSelectionMode.value = current.isNotEmpty()
    }

    fun clearSelection() {
        _selectedItemIds.value = emptySet()
        _isSelectionMode.value = false
    }

    fun toggleFavorite(payload: VaultItemPayload.Document) {
        viewModelScope.launch(Dispatchers.IO) {
            val updatedMetadata = payload.metadata.copy(isFavorite = !payload.metadata.isFavorite)
            metadataService.saveMetadata(updatedMetadata)
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_FAVORITED,
                description = "Toggled favorite for document: ${payload.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun togglePin(payload: VaultItemPayload.Document) {
        viewModelScope.launch(Dispatchers.IO) {
            val isPinnedNow = !payload.metadata.isPinned
            val updatedMetadata = payload.metadata.copy(isPinned = isPinnedNow)
            metadataService.saveMetadata(updatedMetadata)
            auditLogService?.logEvent(
                eventType = if (isPinnedNow) AuditEventType.DOCUMENT_PINNED else AuditEventType.DOCUMENT_UNPINNED,
                description = if (isPinnedNow) "Pinned document: ${payload.metadata.displayName}" else "Unpinned document: ${payload.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun updateDocumentCollection(payload: VaultItemPayload.Document, newCollection: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updatedPayload = payload.copy(documentCategory = newCollection)
            (metadataService as MetadataServiceImpl).saveMetadataWithPayload(updatedPayload)
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_COLLECTION_CHANGED,
                description = "Updated document collection to '$newCollection' for: ${payload.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun addDocumentLabel(payload: VaultItemPayload.Document, labelName: String, colorHex: String = "#3B82F6") {
        if (labelName.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val currentTags = payload.metadata.tags.toMutableList()
            if (currentTags.none { it.name.equals(labelName, ignoreCase = true) }) {
                currentTags.add(VaultTag(name = labelName.trim(), colorHex = colorHex))
                val updatedMetadata = payload.metadata.copy(tags = currentTags)
                metadataService.saveMetadata(updatedMetadata)
                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_LABEL_ADDED,
                    description = "Added label '$labelName' to document: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
            }
        }
    }

    fun removeDocumentLabel(payload: VaultItemPayload.Document, labelId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updatedTags = payload.metadata.tags.filterNot { it.id == labelId }
            val updatedMetadata = payload.metadata.copy(tags = updatedTags)
            metadataService.saveMetadata(updatedMetadata)
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_LABEL_REMOVED,
                description = "Removed label from document: ${payload.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    // Bulk Operations
    fun bulkPinSelected(pin: Boolean) {
        val selected = _selectedItemIds.value
        if (selected.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val docs = activeDocuments.value.filter { selected.contains(it.metadata.id) }
            docs.forEach { payload ->
                val updatedMeta = payload.metadata.copy(isPinned = pin)
                metadataService.saveMetadata(updatedMeta)
            }
            auditLogService?.logEvent(
                eventType = if (pin) AuditEventType.DOCUMENT_PINNED else AuditEventType.DOCUMENT_UNPINNED,
                description = "Bulk ${if (pin) "pinned" else "unpinned"} ${docs.size} document(s)",
                severity = AuditLogSeverity.INFO
            )
            clearSelection()
        }
    }

    fun bulkFavoriteSelected(favorite: Boolean) {
        val selected = _selectedItemIds.value
        if (selected.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val docs = activeDocuments.value.filter { selected.contains(it.metadata.id) }
            docs.forEach { payload ->
                val updatedMeta = payload.metadata.copy(isFavorite = favorite)
                metadataService.saveMetadata(updatedMeta)
            }
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_FAVORITED,
                description = "Bulk ${if (favorite) "favorited" else "unfavorited"} ${docs.size} document(s)",
                severity = AuditLogSeverity.INFO
            )
            clearSelection()
        }
    }

    fun bulkSetCollectionSelected(collectionName: String) {
        val selected = _selectedItemIds.value
        if (selected.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val docs = activeDocuments.value.filter { selected.contains(it.metadata.id) }
            docs.forEach { payload ->
                val updated = payload.copy(documentCategory = collectionName)
                (metadataService as MetadataServiceImpl).saveMetadataWithPayload(updated)
            }
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_COLLECTION_CHANGED,
                description = "Bulk updated collection to '$collectionName' for ${docs.size} document(s)",
                severity = AuditLogSeverity.INFO
            )
            clearSelection()
        }
    }

    fun bulkAddLabelSelected(labelName: String, colorHex: String = "#3B82F6") {
        val selected = _selectedItemIds.value
        if (selected.isEmpty() || labelName.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val docs = activeDocuments.value.filter { selected.contains(it.metadata.id) }
            docs.forEach { payload ->
                val currentTags = payload.metadata.tags.toMutableList()
                if (currentTags.none { it.name.equals(labelName, ignoreCase = true) }) {
                    currentTags.add(VaultTag(name = labelName.trim(), colorHex = colorHex))
                    val updatedMeta = payload.metadata.copy(tags = currentTags)
                    metadataService.saveMetadata(updatedMeta)
                }
            }
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_LABEL_ADDED,
                description = "Bulk added label '$labelName' to ${docs.size} document(s)",
                severity = AuditLogSeverity.INFO
            )
            clearSelection()
        }
    }

    fun requestConfirmation(type: DocumentConfirmationType) {
        _confirmationDialog.value = type
    }

    fun dismissConfirmationDialog() {
        _confirmationDialog.value = null
    }

    fun confirmMoveToTrash(items: List<VaultItemPayload.Document>) {
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { payload ->
                trashService.moveToTrash(payload.metadata.id)
                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_DELETED,
                    description = "Moved document to trash: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
            }
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun confirmPermanentDelete(items: List<VaultItemPayload.Document>) {
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { payload ->
                trashService.permanentlyDelete(payload.metadata.id)
                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_DELETED,
                    description = "Permanently deleted document: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.WARNING
                )
            }
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun confirmRestore(items: List<VaultItemPayload.Document>) {
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { payload ->
                trashService.restoreFromTrash(payload.metadata.id)
                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_RESTORED,
                    description = "Restored document from trash: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
            }
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun importDocuments(context: Context, uris: List<Uri>) {
        viewModelScope.launch(Dispatchers.IO) {
            documentImportService.batchImportDocumentUris(uris).collect { progress ->
                _importProgress.value = progress
                if (progress.isFinished) {
                    _importProgress.value = null
                }
            }
        }
    }

    fun dismissImportProgress() {
        _importProgress.value = null
    }

    // Secure In-Memory Viewing
    fun openDocumentViewer(payload: VaultItemPayload.Document) {
        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            closeDocumentViewer()
            _viewerError.value = "Vault session is locked or inactive."
            return
        }

        viewerLoadJob?.cancel()
        val requestGeneration = ++activeViewerGeneration
        val expectedVaultSessionId = sessionManager?.getVaultSessionId()

        decryptedDocumentBytes?.fill(0)
        decryptedDocumentBytes = null
        _decryptedBytesState.value = null
        _activeViewingItem.value = payload
        _isViewerLoading.value = true
        _viewerError.value = null

        viewerLoadJob = viewModelScope.launch(Dispatchers.IO) {
            var decBytes: ByteArray? = null
            try {
                ensureActive()
                if (!isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, payload.metadata.id)) {
                    purgePreviewTempDir()
                    return@launch
                }

                val encBytesResult = storageService.readEncryptedPayload(payload.metadata.id)
                val encBytes = encBytesResult.getOrThrow()

                ensureActive()
                if (!isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, payload.metadata.id)) {
                    purgePreviewTempDir()
                    return@launch
                }

                val decBytesResult = encryptionService.decrypt(encBytes)
                decBytes = decBytesResult.getOrThrow()

                if (!isActive || !isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, payload.metadata.id)) {
                    decBytes.fill(0)
                    decBytes = null
                    purgePreviewTempDir()
                    return@launch
                }

                decryptedDocumentBytes?.fill(0)
                decryptedDocumentBytes = decBytes
                _decryptedBytesState.value = decBytes
                _isViewerLoading.value = false
                decBytes = null

                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_VIEWED,
                    description = "Opened secure viewer for document: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
            } catch (e: CancellationException) {
                decBytes?.fill(0)
                purgePreviewTempDir()
                throw e
            } catch (e: Exception) {
                decBytes?.fill(0)
                if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, payload.metadata.id)) {
                    _isViewerLoading.value = false
                    _viewerError.value = "Failed decrypting document stream: ${e.localizedMessage}"
                }
            }
        }
    }

    private fun isViewerRequestStillValid(
        requestGeneration: Long,
        expectedVaultSessionId: String?,
        itemId: String
    ): Boolean {
        if (activeViewerGeneration != requestGeneration) return false
        if (_activeViewingItem.value?.metadata?.id != itemId) return false
        val sm = sessionManager ?: return true
        return sm.isApplicationSessionActive.value &&
            sm.isVaultSessionActive.value &&
            sm.getVaultSessionId() == expectedVaultSessionId
    }

    private fun purgePreviewTempDir() {
        previewTempCacheDir?.let { DocumentPreviewTempManager.purgeAllPreviewTempFiles(it) }
    }

    fun closeDocumentViewer() {
        activeViewerGeneration++
        viewerLoadJob?.cancel()
        viewerLoadJob = null

        _activeViewingItem.value = null
        _isViewerLoading.value = false
        _viewerError.value = null

        // Zero-Memory Wipe
        decryptedDocumentBytes?.fill(0)
        decryptedDocumentBytes = null
        _decryptedBytesState.value = null

        purgePreviewTempDir()
    }

    fun exportDocument(context: Context, payload: VaultItemPayload.Document) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val exportResult = exportService.exportItem(
                    payload.metadata.id,
                    ExportDestination(mode = ExportDestinationMode.TEMPORARY_CACHE)
                )
                val filePath = exportResult.getOrNull()
                if (filePath != null) {
                    val exportedFile = File(filePath)
                    val contentUri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        exportedFile
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = payload.mimeType.ifEmpty { "application/octet-stream" }
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val chooser = Intent.createChooser(intent, "Export Decrypted Document")
                    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(chooser)

                    auditLogService?.logEvent(
                        eventType = AuditEventType.DOCUMENT_EXPORTED,
                        description = "Exported document: ${payload.metadata.displayName}",
                        severity = AuditLogSeverity.INFO
                    )
                }
            } catch (_: Exception) {}
        }
    }

    override fun onCleared() {
        super.onCleared()
        closeDocumentViewer()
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

            val documentImportService: DocumentImportService = DocumentImportServiceImpl(
                context = appContext,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                integrityService = integrityService,
                vaultDao = vaultDao,
                auditLogService = auditLogService,
                webVaultSyncCoordinator = syncCoordinator
            )

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService,
                onItemSaved = { item -> syncCoordinator.enqueueUpload(item.id) }
            )

            return DocumentVaultViewModel(
                documentImportService = documentImportService,
                storageRepository = storageRepository,
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = SessionManager.getInstance(context.applicationContext),
                previewTempCacheDir = context.applicationContext.cacheDir
            ) as T
        }
    }
}

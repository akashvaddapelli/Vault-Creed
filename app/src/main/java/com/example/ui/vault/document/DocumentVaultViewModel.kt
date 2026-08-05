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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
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
    val auditLogService: AuditLogService? = null
) : ViewModel() {

    private val _tabMode = MutableStateFlow(DocumentTabMode.ACTIVE_VAULT)
    val tabMode: StateFlow<DocumentTabMode> = _tabMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(DocumentSortOption.NEWEST)
    val sortOption: StateFlow<DocumentSortOption> = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(DocumentFilterOption.ALL)
    val filterOption: StateFlow<DocumentFilterOption> = _filterOption.asStateFlow()

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _confirmationDialog = MutableStateFlow<DocumentConfirmationType?>(null)
    val confirmationDialog: StateFlow<DocumentConfirmationType?> = _confirmationDialog.asStateFlow()

    private val _isGridView = MutableStateFlow(false)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    // Active Viewing Session State
    private val _activeViewingItem = MutableStateFlow<VaultItemPayload.Document?>(null)
    val activeViewingItem: StateFlow<VaultItemPayload.Document?> = _activeViewingItem.asStateFlow()

    private val _decryptedBytesState = MutableStateFlow<ByteArray?>(null)
    val decryptedBytesState: StateFlow<ByteArray?> = _decryptedBytesState.asStateFlow()

    private var decryptedDocumentBytes: ByteArray? = null

    private val _isViewerLoading = MutableStateFlow(false)
    val isViewerLoading: StateFlow<Boolean> = _isViewerLoading.asStateFlow()

    private val _viewerError = MutableStateFlow<String?>(null)
    val viewerError: StateFlow<String?> = _viewerError.asStateFlow()

    private val _importProgress = MutableStateFlow<BatchDocumentImportProgress?>(null)
    val importProgress: StateFlow<BatchDocumentImportProgress?> = _importProgress.asStateFlow()

    private val _allDocumentItems: Flow<List<VaultItemPayload.Document>> = vaultDao.getItemsByCategory(VaultCategoryType.DOCUMENTS.name)
        .map { entities ->
            entities.mapNotNull { entity ->
                val payload = com.example.data.storage.db.VaultEntityMapper.toPayloadDomain(entity)
                payload as? VaultItemPayload.Document
            }
        }

    val activeDocuments: StateFlow<List<VaultItemPayload.Document>> = _allDocumentItems
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.ACTIVE } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val trashedDocuments: StateFlow<List<VaultItemPayload.Document>> = _allDocumentItems
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.TRASHED } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredDocuments: StateFlow<List<VaultItemPayload.Document>> = combine(
        _allDocumentItems,
        _tabMode,
        _searchQuery,
        _sortOption,
        _filterOption
    ) { allItems, tab, query, sort, filter ->
        val source = if (tab == DocumentTabMode.ACTIVE_VAULT) {
            allItems.filter { it.metadata.status == VaultItemStatus.ACTIVE }
        } else {
            allItems.filter { it.metadata.status == VaultItemStatus.TRASHED }
        }

        // Search Filter (Metadata-Only)
        var list = if (query.isBlank()) {
            source
        } else {
            val q = query.lowercase().trim()
            source.filter { doc ->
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

        // Sorting
        when (sort) {
            DocumentSortOption.NEWEST -> list.sortedByDescending { it.metadata.modifiedAt }
            DocumentSortOption.OLDEST -> list.sortedBy { it.metadata.modifiedAt }
            DocumentSortOption.NAME_AZ -> list.sortedBy { it.metadata.displayName.lowercase() }
            DocumentSortOption.NAME_ZA -> list.sortedByDescending { it.metadata.displayName.lowercase() }
            DocumentSortOption.SIZE -> list.sortedByDescending { it.metadata.sizeBytes }
            DocumentSortOption.EXTENSION -> list.sortedBy { it.extension.lowercase() }
            DocumentSortOption.FAVORITES -> list.sortedWith(
                compareByDescending<VaultItemPayload.Document> { it.metadata.isFavorite }
                    .thenByDescending { it.metadata.modifiedAt }
            )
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

    fun toggleGridView(isGrid: Boolean) {
        _isGridView.value = isGrid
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
        _activeViewingItem.value = payload
        _isViewerLoading.value = true
        _viewerError.value = null

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val encBytesResult = storageService.readEncryptedPayload(payload.metadata.id)
                val encBytes = encBytesResult.getOrThrow()
                val decBytesResult = encryptionService.decrypt(encBytes)
                val decBytes = decBytesResult.getOrThrow()

                decryptedDocumentBytes?.fill(0)
                decryptedDocumentBytes = decBytes
                _decryptedBytesState.value = decBytes
                _isViewerLoading.value = false

                auditLogService?.logEvent(
                    eventType = AuditEventType.DOCUMENT_VIEWED,
                    description = "Opened secure viewer for document: ${payload.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
            } catch (e: Exception) {
                _isViewerLoading.value = false
                _viewerError.value = "Failed decrypting document stream: ${e.localizedMessage}"
            }
        }
    }

    fun closeDocumentViewer() {
        _activeViewingItem.value = null
        _isViewerLoading.value = false
        _viewerError.value = null

        // Zero-Memory Wipe
        decryptedDocumentBytes?.fill(0)
        decryptedDocumentBytes = null
        _decryptedBytesState.value = null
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
        // Zero memory purge
        decryptedDocumentBytes?.fill(0)
        decryptedDocumentBytes = null
        _decryptedBytesState.value = null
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

            val documentImportService: DocumentImportService = DocumentImportServiceImpl(
                context = context.applicationContext,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                integrityService = integrityService,
                vaultDao = vaultDao,
                auditLogService = auditLogService
            )

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService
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
                auditLogService = auditLogService
            ) as T
        }
    }
}

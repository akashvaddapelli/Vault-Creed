package com.example.ui.vault.image

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.BaseVaultItem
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
import com.example.data.storage.contract.ThumbnailService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.ExportDestination
import com.example.data.storage.model.ExportDestinationMode
import com.example.data.storage.model.StorageError
import com.example.data.vault.image.ImageImportService
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.data.vault.image.model.BatchImageImportProgress
import com.example.data.vault.image.model.ImportSummary
import com.example.security.SessionManager
import com.example.ui.vault.BoundedImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Gallery View Tab Mode: Vault vs Trash.
 */
enum class GalleryTabMode(val label: String) {
    ACTIVE_VAULT("Vault Gallery"),
    SECURE_TRASH("Recently deleted")
}

/**
 * Sort options supported by the Image Vault.
 */
enum class SortOption(val label: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    NAME_A_Z("Name A-Z"),
    NAME_Z_A("Name Z-A"),
    FILE_SIZE("File Size"),
    IMPORT_DATE("Import Date"),
    FAVORITES_FIRST("Favorites First")
}

/**
 * Metadata filter options supported by the Image Vault.
 */
enum class FilterOption(val label: String) {
    ALL("All Images"),
    FAVORITES("Favorites"),
    RECENTLY_IMPORTED("Recently Imported"),
    RECENTLY_VIEWED("Recently Viewed"),
    LARGE_FILES("Large Files (>5MB)"),
    PNG("PNG"),
    JPEG("JPEG"),
    WEBP("WEBP"),
    GIF("GIF"),
    HEIF("HEIF / HEIC"),
    HDR("HDR")
}

/**
 * Types of confirmation dialogs for destructive or bulk actions.
 */
sealed interface ConfirmationDialogType {
    data class MoveToTrash(val items: List<VaultItemPayload.Image>) : ConfirmationDialogType
    data class PermanentDelete(val items: List<VaultItemPayload.Image>) : ConfirmationDialogType
    data class Restore(val items: List<VaultItemPayload.Image>) : ConfirmationDialogType
}

sealed interface ImageGalleryState {
    object Loading : ImageGalleryState
    data class Success(
        val items: List<VaultItemPayload.Image>,
        val filteredCount: Int,
        val totalCount: Int,
        val importProgress: BatchImageImportProgress? = null,
        val lastImportSummary: ImportSummary? = null
    ) : ImageGalleryState
    object Empty : ImageGalleryState
    data class Error(val message: String) : ImageGalleryState
}

/**
 * Comprehensive ViewModel for the Image Vault & Secure Image Viewer.
 * Orchestrates Favorites, Move to Trash, Restore, Export, Permanent Delete,
 * Multi-Selection Mode, Bulk Actions, Search, Sorting, Filtering, and Audit Logging.
 * Strictly enforces FLAG_SECURE, Zero-Disk Trace, and Memory Zeroization rules.
 */
class ImageGalleryViewModel(
    private val imageImportService: ImageImportService,
    private val storageRepository: StorageRepository,
    private val metadataService: MetadataService,
    private val trashService: TrashService,
    private val exportService: ExportService,
    private val auditLogService: AuditLogService,
    private val thumbnailService: ThumbnailService,
    private val integrityService: IntegrityService,
    private val sessionManager: SessionManager? = null,
    private val cacheCleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val imageDecoder: (ByteArray, Int) -> BoundedImageDecoder.DecodeResult = { bytes, maxDim ->
        BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
    }
) : ViewModel() {

    private val _rawActiveItems = MutableStateFlow<List<VaultItemPayload.Image>>(emptyList())
    private val _rawTrashedItems = MutableStateFlow<List<VaultItemPayload.Image>>(emptyList())

    private val _galleryState = MutableStateFlow<ImageGalleryState>(ImageGalleryState.Loading)
    val galleryState: StateFlow<ImageGalleryState> = _galleryState.asStateFlow()

    private val _tabMode = MutableStateFlow(GalleryTabMode.ACTIVE_VAULT)
    val tabMode: StateFlow<GalleryTabMode> = _tabMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(SortOption.NEWEST)
    val sortOption: StateFlow<SortOption> = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(FilterOption.ALL)
    val filterOption: StateFlow<FilterOption> = _filterOption.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    private val _confirmationDialog = MutableStateFlow<ConfirmationDialogType?>(null)
    val confirmationDialog: StateFlow<ConfirmationDialogType?> = _confirmationDialog.asStateFlow()

    private val _bulkProgress = MutableStateFlow<Pair<String, Float>?>(null)
    val bulkProgress: StateFlow<Pair<String, Float>?> = _bulkProgress.asStateFlow()

    private val _activeViewerItem = MutableStateFlow<VaultItemPayload.Image?>(null)
    val activeViewerItem: StateFlow<VaultItemPayload.Image?> = _activeViewerItem.asStateFlow()

    private val _viewerDecryptedBitmap = MutableStateFlow<Bitmap?>(null)
    val viewerDecryptedBitmap: StateFlow<Bitmap?> = _viewerDecryptedBitmap.asStateFlow()

    private val _viewerLoading = MutableStateFlow(false)
    val viewerLoading: StateFlow<Boolean> = _viewerLoading.asStateFlow()

    private val _viewerError = MutableStateFlow<String?>(null)
    val viewerError: StateFlow<String?> = _viewerError.asStateFlow()

    private val _thumbnailBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val thumbnailBitmaps: StateFlow<Map<String, Bitmap>> = _thumbnailBitmaps.asStateFlow()

    private val _integrityCheckState = MutableStateFlow<Pair<String, IntegrityVerificationState?>?>(null)
    val integrityCheckState: StateFlow<Pair<String, IntegrityVerificationState?>?> = _integrityCheckState.asStateFlow()

    private var viewerLoadJob: Job? = null
    @Volatile
    private var activeViewerGeneration: Long = 0L

    init {
        sessionManager?.let { sm ->
            combine(sm.isApplicationSessionActive, sm.isVaultSessionActive) { appActive, vaultActive ->
                appActive && vaultActive
            }
                .onEach { active ->
                    if (!active) {
                        purgeSessionMemory()
                    }
                }
                .launchIn(viewModelScope)
        }
        observeVaultData()
    }

    private suspend fun toImagePayload(baseItem: BaseVaultItem): VaultItemPayload.Image {
        if (metadataService is MetadataServiceImpl) {
            val payload = metadataService.getPayload(baseItem.id).getOrNull() as? VaultItemPayload.Image
            if (payload != null) {
                return payload
            }
        }
        return VaultItemPayload.Image(metadata = baseItem, mimeType = "image/jpeg")
    }

    private fun observeVaultData() {
        viewModelScope.launch {
            launch {
                runCatching {
                    trashService.applyRetentionPolicy(
                        com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                    )
                }
            }

            // Observe Active Vault Items
            launch {
                storageRepository.observeItemsByCategory(VaultCategoryType.IMAGES).collect { baseItems ->
                    _rawActiveItems.value = baseItems.map { toImagePayload(it) }
                    updateProcessedGalleryState()
                }
            }

            // Observe Trashed Items
            launch {
                trashService.observeTrashedItems().collect { trashedBaseItems ->
                    _rawTrashedItems.value = trashedBaseItems
                        .filter { it.category == VaultCategoryType.IMAGES }
                        .map { toImagePayload(it) }
                    updateProcessedGalleryState()
                }
            }
        }
    }

    fun setTabMode(mode: GalleryTabMode) {
        _tabMode.value = mode
        clearSelection()
        updateProcessedGalleryState()
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
        val resultCount = updateProcessedGalleryState()
        if (query.isNotBlank()) {
            val queryLength = query.length
            val tabName = _tabMode.value.name
            viewModelScope.launch {
                auditLogService.logEvent(
                    eventType = AuditEventType.SEARCH_PERFORMED,
                    description = "Image vault search performed (screen=IMAGE_VAULT, category=${VaultCategoryType.IMAGES.name}, tab=$tabName, queryLength=$queryLength, resultCount=$resultCount)",
                    severity = AuditLogSeverity.INFO,
                    metadataJson = "{\"screen\":\"IMAGE_VAULT\",\"category\":\"${VaultCategoryType.IMAGES.name}\",\"tab\":\"$tabName\",\"queryLength\":$queryLength,\"resultCount\":$resultCount}"
                )
            }
        }
    }

    fun setSortOption(option: SortOption) {
        _sortOption.value = option
        updateProcessedGalleryState()
    }

    fun setFilterOption(option: FilterOption) {
        _filterOption.value = option
        updateProcessedGalleryState()
    }

    private fun updateProcessedGalleryState(): Int {
        val rawSource = if (_tabMode.value == GalleryTabMode.ACTIVE_VAULT) _rawActiveItems.value else _rawTrashedItems.value
        val totalCount = rawSource.size

        if (rawSource.isEmpty()) {
            _galleryState.value = ImageGalleryState.Empty
            return 0
        }

        val query = _searchQuery.value.trim().lowercase()
        val filter = _filterOption.value
        val sort = _sortOption.value

        // Step 1: Filter by metadata query
        var processed = rawSource.filter { item ->
            if (query.isBlank()) true else item.metadata.matchesMetadataQuery(query)
        }

        // Step 2: Filter by category / format / attribute
        processed = processed.filter { item ->
            val meta = item.metadata
            val name = meta.displayName.lowercase()
            val size = meta.sizeBytes
            val now = System.currentTimeMillis()

            when (filter) {
                FilterOption.ALL -> true
                FilterOption.FAVORITES -> meta.isFavorite
                FilterOption.RECENTLY_IMPORTED -> (now - meta.createdAt) <= (24 * 60 * 60 * 1000L)
                FilterOption.RECENTLY_VIEWED -> meta.lastViewedAt != null
                FilterOption.LARGE_FILES -> size >= (5 * 1024 * 1024L)
                FilterOption.PNG -> name.endsWith(".png") || item.mimeType.contains("png")
                FilterOption.JPEG -> name.endsWith(".jpg") || name.endsWith(".jpeg") || item.mimeType.contains("jpeg")
                FilterOption.WEBP -> name.endsWith(".webp") || item.mimeType.contains("webp")
                FilterOption.GIF -> name.endsWith(".gif") || item.mimeType.contains("gif")
                FilterOption.HEIF -> name.endsWith(".heic") || name.endsWith(".heif")
                FilterOption.HDR -> item.isHdr == true
            }
        }

        // Step 3: Sorting
        processed = when (sort) {
            SortOption.NEWEST -> processed.sortedByDescending { it.metadata.modifiedAt }
            SortOption.OLDEST -> processed.sortedBy { it.metadata.modifiedAt }
            SortOption.NAME_A_Z -> processed.sortedBy { it.metadata.displayName.lowercase() }
            SortOption.NAME_Z_A -> processed.sortedByDescending { it.metadata.displayName.lowercase() }
            SortOption.FILE_SIZE -> processed.sortedByDescending { it.metadata.sizeBytes }
            SortOption.IMPORT_DATE -> processed.sortedByDescending { it.metadata.createdAt }
            SortOption.FAVORITES_FIRST -> processed.sortedWith(
                compareByDescending<VaultItemPayload.Image> { it.metadata.isFavorite }
                    .thenByDescending { it.metadata.modifiedAt }
            )
        }

        if (processed.isEmpty()) {
            _galleryState.value = ImageGalleryState.Empty
        } else {
            val currentSuccess = _galleryState.value as? ImageGalleryState.Success
            _galleryState.value = ImageGalleryState.Success(
                items = processed,
                filteredCount = processed.size,
                totalCount = totalCount,
                importProgress = currentSuccess?.importProgress,
                lastImportSummary = currentSuccess?.lastImportSummary
            )
            loadThumbnailsFor(processed)
        }
        return processed.size
    }

    private fun loadThumbnailsFor(items: List<VaultItemPayload.Image>) {
        viewModelScope.launch(Dispatchers.IO) {
            val currentMap = _thumbnailBitmaps.value.toMutableMap()
            var mapChanged = false
            items.forEach { imageItem ->
                val id = imageItem.metadata.id
                if (!currentMap.containsKey(id)) {
                    if (!thumbnailService.hasThumbnail(id)) {
                        val rawResult = storageRepository.getItemRawBytes(id)
                        val rawBytes = rawResult.getOrNull()
                        if (rawBytes != null) {
                            thumbnailService.generateAndStoreThumbnail(id, rawBytes)
                            rawBytes.fill(0)
                        }
                    }
                    val thumbResult = thumbnailService.getDecryptedThumbnailBitmap(id)
                    thumbResult.getOrNull()?.let { bitmap ->
                        currentMap[id] = bitmap
                        mapChanged = true
                    }
                }
            }
            if (mapChanged) {
                _thumbnailBitmaps.value = currentMap
            }
        }
    }

    // --- Selection Mode Logic ---
    fun toggleSelectionMode() {
        val newMode = !_isSelectionMode.value
        _isSelectionMode.value = newMode
        if (!newMode) {
            _selectedItemIds.value = emptySet()
        }
    }

    fun toggleItemSelection(id: String) {
        val current = _selectedItemIds.value.toMutableSet()
        if (current.contains(id)) {
            current.remove(id)
        } else {
            current.add(id)
        }
        _selectedItemIds.value = current
        if (current.isEmpty() && _isSelectionMode.value) {
            _isSelectionMode.value = false
        }
    }

    fun selectAll() {
        val currentItems = (_galleryState.value as? ImageGalleryState.Success)?.items ?: emptyList()
        _selectedItemIds.value = currentItems.map { it.metadata.id }.toSet()
        _isSelectionMode.value = true
    }

    fun deselectAll() {
        _selectedItemIds.value = emptySet()
        _isSelectionMode.value = false
    }

    fun clearSelection() {
        _selectedItemIds.value = emptySet()
        _isSelectionMode.value = false
    }

    // --- Part 1: Favorites ---
    fun toggleFavorite(item: VaultItemPayload.Image) {
        viewModelScope.launch {
            val targetState = !item.metadata.isFavorite
            metadataService.updateMetadata(item.metadata.id) { current ->
                current.copy(isFavorite = targetState, modifiedAt = System.currentTimeMillis())
            }
            auditLogService.logEvent(
                eventType = if (targetState) AuditEventType.IMAGE_FAVORITED else AuditEventType.IMAGE_UNFAVORITED,
                description = "Image asset ID ${item.metadata.id} (${item.metadata.displayName}) favorite status set to $targetState",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    // --- Part 2: Move to Secure Trash ---
    fun requestMoveToTrash(items: List<VaultItemPayload.Image>) {
        if (items.isEmpty()) return
        _confirmationDialog.value = ConfirmationDialogType.MoveToTrash(items)
    }

    fun confirmMoveToTrash(items: List<VaultItemPayload.Image>) {
        _confirmationDialog.value = null
        viewModelScope.launch {
            _bulkProgress.value = Pair("Moving ${items.size} items to Secure Trash...", 0f)
            items.forEachIndexed { index, item ->
                trashService.moveToTrash(item.metadata.id)
                auditLogService.logEvent(
                    eventType = AuditEventType.IMAGE_MOVED_TO_TRASH,
                    description = "Moved image ${item.metadata.displayName} (ID: ${item.metadata.id}) to Secure Trash",
                    severity = AuditLogSeverity.INFO
                )
                _bulkProgress.value = Pair("Moving ${index + 1}/${items.size}...", (index + 1).toFloat() / items.size)
            }
            _bulkProgress.value = null
            clearSelection()
        }
    }

    // --- Part 3: Restore ---
    fun requestRestore(items: List<VaultItemPayload.Image>) {
        if (items.isEmpty()) return
        _confirmationDialog.value = ConfirmationDialogType.Restore(items)
    }

    fun confirmRestore(items: List<VaultItemPayload.Image>) {
        _confirmationDialog.value = null
        viewModelScope.launch {
            _bulkProgress.value = Pair("Restoring ${items.size} items to Encrypted Vault...", 0f)
            items.forEachIndexed { index, item ->
                trashService.restoreFromTrash(item.metadata.id)
                auditLogService.logEvent(
                    eventType = AuditEventType.IMAGE_RESTORED,
                    description = "Restored image ${item.metadata.displayName} (ID: ${item.metadata.id}) back to Vault",
                    severity = AuditLogSeverity.INFO
                )
                _bulkProgress.value = Pair("Restoring ${index + 1}/${items.size}...", (index + 1).toFloat() / items.size)
            }
            _bulkProgress.value = null
            clearSelection()
        }
    }

    // --- Part 4: Export ---
    fun exportItems(context: Context, items: List<VaultItemPayload.Image>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            _bulkProgress.value = Pair("Preparing ${items.size} images for secure export...", 0f)
            val exportedUris = mutableListOf<Uri>()

            items.forEachIndexed { index, item ->
                val exportResult = exportService.exportItem(
                    item.metadata.id,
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
                    exportedUris.add(contentUri)

                    auditLogService.logEvent(
                        eventType = AuditEventType.IMAGE_EXPORTED,
                        description = "Exported decrypted temporary image copy of ${item.metadata.displayName}",
                        severity = AuditLogSeverity.INFO
                    )
                }
                _bulkProgress.value = Pair("Exporting ${index + 1}/${items.size}...", (index + 1).toFloat() / items.size)
            }

            _bulkProgress.value = null

            if (exportedUris.isNotEmpty()) {
                val intent = if (exportedUris.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_STREAM, exportedUris.first())
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(exportedUris))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }

                val chooser = Intent.createChooser(intent, "Export Encrypted Image(s)")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }

            clearSelection()
        }
    }

    // --- Part 5: Permanent Delete ---
    fun requestPermanentDelete(items: List<VaultItemPayload.Image>) {
        if (items.isEmpty()) return
        _confirmationDialog.value = ConfirmationDialogType.PermanentDelete(items)
    }

    fun confirmPermanentDelete(items: List<VaultItemPayload.Image>) {
        _confirmationDialog.value = null
        viewModelScope.launch {
            _bulkProgress.value = Pair("Permanently deleting ${items.size} items...", 0f)
            items.forEachIndexed { index, item ->
                val id = item.metadata.id
                trashService.permanentlyDelete(id)
                thumbnailService.invalidateThumbnail(id)

                // Remove bitmap cached in memory
                val map = _thumbnailBitmaps.value.toMutableMap()
                map.remove(id)?.recycle()
                _thumbnailBitmaps.value = map

                auditLogService.logEvent(
                    eventType = AuditEventType.IMAGE_DELETED,
                    description = "Permanently deleted encrypted payload, thumbnail, and metadata for item ID: $id (${item.metadata.displayName})",
                    severity = AuditLogSeverity.WARNING
                )
                _bulkProgress.value = Pair("Deleting ${index + 1}/${items.size}...", (index + 1).toFloat() / items.size)
            }
            _bulkProgress.value = null
            clearSelection()
        }
    }

    fun dismissConfirmationDialog() {
        _confirmationDialog.value = null
    }

    // --- Import ---
    fun importImageUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val startTime = System.currentTimeMillis()

        viewModelScope.launch {
            auditLogService.logEvent(
                eventType = AuditEventType.BULK_OPERATION_STARTED,
                description = "Started batch import of ${uris.size} image assets",
                severity = AuditLogSeverity.INFO
            )

            imageImportService.batchImportImageUris(uris).collect { progress ->
                val currentItems = (_galleryState.value as? ImageGalleryState.Success)?.items ?: emptyList()
                var summary: ImportSummary? = null

                if (progress.isFinished) {
                    val duration = System.currentTimeMillis() - startTime
                    val totalSize = progress.importedItems.sumOf { it.sizeBytes }
                    val avgTime = if (progress.totalCount > 0) duration / progress.totalCount else 0L

                    summary = ImportSummary(
                        importedCount = progress.importedItems.size,
                        failedCount = progress.failedItems.size,
                        duplicateCount = progress.duplicatesCount,
                        corruptedCount = progress.failedItems.count { it.second is StorageError.CorruptedData },
                        cancelledCount = 0,
                        totalImportDurationMs = duration,
                        totalSizeBytesImported = totalSize,
                        averageImportTimeMs = avgTime
                    )

                    auditLogService.logEvent(
                        eventType = AuditEventType.BULK_OPERATION_COMPLETED,
                        description = "Completed batch import. Imported: ${progress.importedItems.size}, Duplicates: ${progress.duplicatesCount}, Failed: ${progress.failedItems.size}",
                        severity = AuditLogSeverity.INFO
                    )
                }

                _galleryState.value = ImageGalleryState.Success(
                    items = currentItems,
                    filteredCount = currentItems.size,
                    totalCount = currentItems.size,
                    importProgress = if (progress.isFinished) null else progress,
                    lastImportSummary = summary
                )
            }
        }
    }

    // --- Viewer Control & Integrity Verification ---
    fun verifyImageIntegrity(itemId: String) {
        viewModelScope.launch {
            _integrityCheckState.value = Pair(itemId, null)
            withContext(Dispatchers.IO) {
                val state = integrityService.verifyIntegrity(itemId)
                _integrityCheckState.value = Pair(itemId, state)
            }
        }
    }

    fun openImageViewer(item: VaultItemPayload.Image) {
        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            purgeSessionMemory()
            _viewerError.value = "Vault session is locked or inactive."
            return
        }

        viewerLoadJob?.cancel()
        val requestGeneration = ++activeViewerGeneration
        val expectedVaultSessionId = sessionManager?.getVaultSessionId()

        _viewerDecryptedBitmap.value?.let { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        _viewerDecryptedBitmap.value = null
        _integrityCheckState.value = null
        _activeViewerItem.value = item
        _viewerLoading.value = true
        _viewerError.value = null

        viewerLoadJob = viewModelScope.launch {
            auditLogService.logEvent(
                eventType = AuditEventType.VIEW_SESSION_STARTED,
                description = "Started viewing session for image asset ID: ${item.metadata.id}",
                severity = AuditLogSeverity.INFO
            )
            auditLogService.logEvent(
                eventType = AuditEventType.IMAGE_VIEWED,
                description = "User requested decrypted viewing of ${item.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )

            withContext(Dispatchers.IO) {
                var rawBytes: ByteArray? = null
                var decodedBitmap: Bitmap? = null
                try {
                    ensureActive()
                    if (!isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        clearStaleViewerIfSameGeneration(requestGeneration)
                        return@withContext
                    }

                    val payloadResult = storageRepository.getItemRawBytes(item.metadata.id)
                    rawBytes = payloadResult.getOrNull()

                    if (!isActive || !isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        rawBytes?.fill(0)
                        rawBytes = null
                        clearStaleViewerIfSameGeneration(requestGeneration)
                        return@withContext
                    }

                    if (rawBytes == null) {
                        if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                            _viewerError.value = "Failed to decrypt image payload."
                            _viewerLoading.value = false
                        }
                        auditLogService.logEvent(
                            eventType = AuditEventType.CORRUPTED_IMAGE_DETECTED,
                            description = "Payload missing or corrupted for item ID: ${item.metadata.id}",
                            severity = AuditLogSeverity.ERROR
                        )
                        return@withContext
                    }

                    val decodeResult = imageDecoder(rawBytes, BoundedImageDecoder.DEFAULT_MAX_DIMENSION_PX)
                    rawBytes.fill(0)
                    rawBytes = null

                    if (!isActive || !isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        if (decodeResult is BoundedImageDecoder.DecodeResult.Success && !decodeResult.bitmap.isRecycled) {
                            decodeResult.bitmap.recycle()
                        }
                        clearStaleViewerIfSameGeneration(requestGeneration)
                        return@withContext
                    }

                    when (decodeResult) {
                        is BoundedImageDecoder.DecodeResult.Success -> {
                            decodedBitmap = decodeResult.bitmap
                        }
                        is BoundedImageDecoder.DecodeResult.OutOfMemory -> {
                            if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                                _viewerError.value = decodeResult.message
                                _viewerLoading.value = false
                            }
                            return@withContext
                        }
                        is BoundedImageDecoder.DecodeResult.InvalidOrCorrupt -> {
                            if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                                _viewerError.value = decodeResult.message
                                _viewerLoading.value = false
                            }
                            auditLogService.logEvent(
                                eventType = AuditEventType.CORRUPTED_IMAGE_DETECTED,
                                description = "Bitmap decoding failed for item ID: ${item.metadata.id}",
                                severity = AuditLogSeverity.ERROR
                            )
                            return@withContext
                        }
                    }

                    // Update lastOpenedAt and lastViewedAt timestamps
                    val viewedAt = System.currentTimeMillis()
                    metadataService.updateMetadata(item.metadata.id) {
                        it.copy(lastOpenedAt = viewedAt, lastViewedAt = viewedAt)
                    }

                    if (!isActive || !isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
                        decodedBitmap = null
                        clearStaleViewerIfSameGeneration(requestGeneration)
                        return@withContext
                    }

                    _viewerDecryptedBitmap.value = decodedBitmap
                    decodedBitmap = null
                    _viewerLoading.value = false
                } catch (e: CancellationException) {
                    rawBytes?.fill(0)
                    rawBytes = null
                    decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    decodedBitmap = null
                    throw e
                } catch (e: OutOfMemoryError) {
                    rawBytes?.fill(0)
                    rawBytes = null
                    decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    decodedBitmap = null
                    if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        _viewerError.value = "Image is too large to display safely in memory."
                        _viewerLoading.value = false
                    }
                } catch (e: Exception) {
                    rawBytes?.fill(0)
                    rawBytes = null
                    decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    decodedBitmap = null
                    if (isViewerRequestStillValid(requestGeneration, expectedVaultSessionId, item.metadata.id)) {
                        _viewerError.value = "Error opening image: ${e.message}"
                        _viewerLoading.value = false
                    }
                } finally {
                    rawBytes?.fill(0)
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
        if (_activeViewerItem.value?.metadata?.id != itemId) return false
        val sm = sessionManager ?: return true
        return sm.isApplicationSessionActive.value &&
            sm.isVaultSessionActive.value &&
            sm.getVaultSessionId() == expectedVaultSessionId
    }

    private fun clearStaleViewerIfSameGeneration(requestGeneration: Long) {
        if (activeViewerGeneration == requestGeneration) {
            purgeSessionMemory()
        }
    }

    fun closeImageViewer() {
        val item = _activeViewerItem.value
        purgeSessionMemory()
        if (item != null) {
            viewModelScope.launch {
                auditLogService.logEvent(
                    eventType = AuditEventType.IMAGE_CLOSED,
                    description = "Closed view session for image ${item.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
                auditLogService.logEvent(
                    eventType = AuditEventType.VIEW_SESSION_ENDED,
                    description = "Ended viewing session for image asset ID: ${item.metadata.id}",
                    severity = AuditLogSeverity.INFO
                )
            }
        }
    }

    fun navigateNext() {
        val currentItem = _activeViewerItem.value ?: return
        val items = (_galleryState.value as? ImageGalleryState.Success)?.items ?: return
        val currentIndex = items.indexOfFirst { it.metadata.id == currentItem.metadata.id }
        if (currentIndex != -1 && currentIndex < items.size - 1) {
            purgeSessionMemory()
            openImageViewer(items[currentIndex + 1])
        }
    }

    fun navigatePrevious() {
        val currentItem = _activeViewerItem.value ?: return
        val items = (_galleryState.value as? ImageGalleryState.Success)?.items ?: return
        val currentIndex = items.indexOfFirst { it.metadata.id == currentItem.metadata.id }
        if (currentIndex > 0) {
            purgeSessionMemory()
            openImageViewer(items[currentIndex - 1])
        }
    }

    fun purgeSessionMemory() {
        activeViewerGeneration++
        viewerLoadJob?.cancel()
        viewerLoadJob = null
        _viewerDecryptedBitmap.value?.let { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        _viewerDecryptedBitmap.value = null
        _activeViewerItem.value = null
        _viewerLoading.value = false
        _viewerError.value = null
        _integrityCheckState.value = null
    }

    override fun onCleared() {
        super.onCleared()
        purgeSessionMemory()
        _thumbnailBitmaps.value.values.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        _thumbnailBitmaps.value = emptyMap()
        val cleanupScope = CoroutineScope(SupervisorJob() + cacheCleanupDispatcher)
        cleanupScope.launch {
            try {
                exportService.clearExportedCache()
            } catch (_: Exception) {
            } finally {
                cleanupScope.cancel()
            }
        }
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
            val thumbnailService: ThumbnailService = ThumbnailServiceImpl(appContext, encryptionService)
            val exportService: ExportService = ExportServiceImpl(appContext, storageService, encryptionService, metadataService)

            val imageImportService: ImageImportService = ImageImportServiceImpl(
                context = appContext,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                integrityService = integrityService,
                vaultDao = vaultDao,
                auditLogService = auditLogService,
                thumbnailService = thumbnailService,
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

            return ImageGalleryViewModel(
                imageImportService = imageImportService,
                storageRepository = storageRepository,
                metadataService = metadataService,
                trashService = trashService,
                exportService = exportService,
                auditLogService = auditLogService,
                thumbnailService = thumbnailService,
                integrityService = integrityService,
                sessionManager = SessionManager.getInstance(context.applicationContext)
            ) as T
        }
    }
}

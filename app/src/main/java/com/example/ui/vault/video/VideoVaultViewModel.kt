package com.example.ui.vault.video

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.model.VaultTag
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.ExportService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.ThumbnailService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportService
import com.example.security.SessionManager
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID

enum class VideoTabMode { ACTIVE_VAULT, SECURE_TRASH }

enum class VideoSortOption(val displayName: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    DURATION_DESC("Longest Duration"),
    DURATION_ASC("Shortest Duration"),
    RESOLUTION_DESC("Highest Resolution"),
    SIZE_DESC("Largest File Size"),
    TITLE_ASC("Title (A-Z)"),
    FAVORITES_FIRST("Favorites First")
}

enum class VideoFilterOption(val displayName: String) {
    ALL("All Videos"),
    FAVORITES("Favorites Only"),
    PINNED("Pinned Only"),
    HD_720P("HD (720p+)"),
    FULL_HD_1080P("Full HD (1080p+)"),
    FOUR_K("4K Ultra HD"),
    SHORT_VIDEOS("Short (<1 min)"),
    LONG_VIDEOS("Long (>10 min)"),
    LARGE_VIDEOS("Large (>100 MB)")
}

enum class VideoConfirmationType {
    MOVE_TO_TRASH,
    PERMANENT_DELETE,
    RESTORE
}

data class VideoImportProgress(
    val totalCount: Int,
    val processedCount: Int,
    val currentFileName: String,
    val importedItems: List<VaultItemPayload.Video> = emptyList(),
    val duplicatesCount: Int = 0,
    val failedItems: List<String> = emptyList(),
    val isFinished: Boolean = false
)

data class VideoFilterState(
    val query: String,
    val sort: VideoSortOption,
    val filter: VideoFilterOption,
    val collection: String?
)

/**
 * ViewModel managing state, filters, sorting, SAF import pipelines,
 * multi-selection bulk operations, statistics, and secure player session lifecycle for Video Vault.
 */
class VideoVaultViewModel(
    val metadataService: MetadataService,
    val storageService: StorageService,
    val encryptionService: com.example.data.storage.contract.EncryptionService,
    val thumbnailService: ThumbnailService,
    val videoImportService: VideoImportService,
    val trashService: TrashService? = null,
    val exportService: ExportService? = null,
    val auditLogService: AuditLogService? = null,
    val sessionManager: SessionManager? = null
) : ViewModel() {

    private val _tabMode = MutableStateFlow(VideoTabMode.ACTIVE_VAULT)
    val tabMode: StateFlow<VideoTabMode> = _tabMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(VideoSortOption.NEWEST)
    val sortOption: StateFlow<VideoSortOption> = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(VideoFilterOption.ALL)
    val filterOption: StateFlow<VideoFilterOption> = _filterOption.asStateFlow()

    private val _selectedCollectionFilter = MutableStateFlow<String?>(null)
    val selectedCollectionFilter: StateFlow<String?> = _selectedCollectionFilter.asStateFlow()

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    val isSelectionMode: StateFlow<Boolean> = _selectedItemIds
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _isGridView = MutableStateFlow(true)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    private val _isStatisticsVisible = MutableStateFlow(false)
    val isStatisticsVisible: StateFlow<Boolean> = _isStatisticsVisible.asStateFlow()

    private val _activePlayingItem = MutableStateFlow<VaultItemPayload.Video?>(null)
    val activePlayingItem: StateFlow<VaultItemPayload.Video?> = _activePlayingItem.asStateFlow()

    private var activePlayerCleanup: (() -> Unit)? = null

    private val _importProgress = MutableStateFlow<VideoImportProgress?>(null)
    val importProgress: StateFlow<VideoImportProgress?> = _importProgress.asStateFlow()

    private val _confirmationDialog = MutableStateFlow<VideoConfirmationType?>(null)
    val confirmationDialog: StateFlow<VideoConfirmationType?> = _confirmationDialog.asStateFlow()

    // Raw Videos Flow
    private val _allVideos = MutableStateFlow<List<VaultItemPayload.Video>>(emptyList())

    val activeVideos: StateFlow<List<VaultItemPayload.Video>> = _allVideos
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.ACTIVE } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val trashedVideos: StateFlow<List<VaultItemPayload.Video>> = _allVideos
        .map { list -> list.filter { it.metadata.status == VaultItemStatus.TRASHED } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val availableCollections: StateFlow<List<String>> = activeVideos
        .map { list ->
            list.mapNotNull { it.metadata.notes?.takeIf { col -> col.isNotBlank() } }
                .distinct()
                .sorted()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val filterState: Flow<VideoFilterState> = combine(
        _searchQuery,
        _sortOption,
        _filterOption,
        _selectedCollectionFilter
    ) { query, sort, filter, collection ->
        VideoFilterState(query, sort, filter, collection)
    }

    // Combined Filtered & Sorted Videos
    val filteredVideos: StateFlow<List<VaultItemPayload.Video>> = combine(
        _tabMode,
        _allVideos,
        filterState
    ) { tab, allList, fState ->
        val baseList = if (tab == VideoTabMode.ACTIVE_VAULT) {
            allList.filter { it.metadata.status == VaultItemStatus.ACTIVE }
        } else {
            allList.filter { it.metadata.status == VaultItemStatus.TRASHED }
        }

        // 1. Metadata-Only Search
        var result = if (fState.query.isBlank()) {
            baseList
        } else {
            val q = fState.query.lowercase().trim()
            baseList.filter { video ->
                video.metadata.displayName.lowercase().contains(q) ||
                        video.codecPlaceholder.lowercase().contains(q) ||
                        video.mimeType.lowercase().contains(q) ||
                        (video.metadata.notes?.lowercase()?.contains(q) == true) ||
                        video.metadata.tags.any { tag -> tag.name.lowercase().contains(q) }
            }
        }

        // 2. Collection Filter
        if (!fState.collection.isNullOrBlank()) {
            result = result.filter { it.metadata.notes?.equals(fState.collection, ignoreCase = true) == true }
        }

        // 3. Category/Type Filter
        result = when (fState.filter) {
            VideoFilterOption.ALL -> result
            VideoFilterOption.FAVORITES -> result.filter { it.metadata.isFavorite }
            VideoFilterOption.PINNED -> result.filter { it.metadata.isPinned }
            VideoFilterOption.HD_720P -> result.filter { maxOf(it.width, it.height) >= 1280 || minOf(it.width, it.height) >= 720 }
            VideoFilterOption.FULL_HD_1080P -> result.filter { maxOf(it.width, it.height) >= 1920 || minOf(it.width, it.height) >= 1080 }
            VideoFilterOption.FOUR_K -> result.filter { maxOf(it.width, it.height) >= 3840 || minOf(it.width, it.height) >= 2160 }
            VideoFilterOption.SHORT_VIDEOS -> result.filter { it.durationMs in 1..60000 }
            VideoFilterOption.LONG_VIDEOS -> result.filter { it.durationMs >= 600000 }
            VideoFilterOption.LARGE_VIDEOS -> result.filter { it.metadata.sizeBytes >= 100 * 1024 * 1024 }
        }

        // 4. Sorting
        result = when (fState.sort) {
            VideoSortOption.NEWEST -> result.sortedByDescending { it.metadata.createdAt }
            VideoSortOption.OLDEST -> result.sortedBy { it.metadata.createdAt }
            VideoSortOption.DURATION_DESC -> result.sortedByDescending { it.durationMs }
            VideoSortOption.DURATION_ASC -> result.sortedBy { it.durationMs }
            VideoSortOption.RESOLUTION_DESC -> result.sortedByDescending { maxOf(it.width, it.height) }
            VideoSortOption.SIZE_DESC -> result.sortedByDescending { it.metadata.sizeBytes }
            VideoSortOption.TITLE_ASC -> result.sortedBy { it.metadata.displayName.lowercase() }
            VideoSortOption.FAVORITES_FIRST -> result.sortedWith(
                compareByDescending<VaultItemPayload.Video> { it.metadata.isFavorite }
                    .thenByDescending { it.metadata.createdAt }
            )
        }

        result
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val videoStatistics: StateFlow<VideoVaultStatistics> = activeVideos
        .map { list ->
            val totalCount = list.size
            val totalSize = list.sumOf { it.metadata.sizeBytes }
            val totalDuration = list.sumOf { it.durationMs }
            val favorites = list.count { it.metadata.isFavorite }
            val pinned = list.count { it.metadata.isPinned }

            val resMap = mutableMapOf<String, Int>()
            val codecMap = mutableMapOf<String, Int>()
            val colMap = mutableMapOf<String, Int>()

            var maxVideo: VaultItemPayload.Video? = null

            list.forEach { vid ->
                val resLabel = getResLabel(vid.width, vid.height)
                resMap[resLabel] = (resMap[resLabel] ?: 0) + 1

                val cName = vid.codecPlaceholder.ifBlank { "H.264" }
                codecMap[cName] = (codecMap[cName] ?: 0) + 1

                val col = vid.metadata.notes?.takeIf { it.isNotBlank() } ?: "Personal"
                colMap[col] = (colMap[col] ?: 0) + 1

                if (maxVideo == null || vid.metadata.sizeBytes > maxVideo!!.metadata.sizeBytes) {
                    maxVideo = vid
                }
            }

            val avgDuration = if (totalCount > 0) (totalDuration / 1000) / totalCount else 0L

            VideoVaultStatistics(
                totalVideos = totalCount,
                totalSizeBytes = totalSize,
                totalDurationMs = totalDuration,
                favoritesCount = favorites,
                pinnedCount = pinned,
                resolutionBreakdown = resMap,
                codecBreakdown = codecMap,
                collectionsCount = colMap,
                averageResolution = if (resMap.isNotEmpty()) resMap.maxByOrNull { it.value }?.key ?: "N/A" else "N/A",
                averageDurationSecs = avgDuration,
                largestVideoName = maxVideo?.metadata?.displayName ?: "N/A",
                largestVideoSize = maxVideo?.metadata?.sizeBytes ?: 0L
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, VideoVaultStatistics())

    init {
        if (sessionManager != null) {
            combine(
                sessionManager.isApplicationSessionActive,
                sessionManager.isVaultSessionActive
            ) { appActive, vaultActive -> appActive && vaultActive }
                .distinctUntilChanged()
                .onEach { active ->
                    if (!active) {
                        closeVideoPlayer()
                    }
                }
                .launchIn(viewModelScope)
        }
        refreshVideos()
    }

    private fun String?.isNull_or_empty_clean(str: String?): Boolean = str == null || str.trim().isEmpty()

    fun refreshVideos() {
        viewModelScope.launch {
            runCatching {
                trashService?.applyRetentionPolicy(
                    com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                )
            }
            if (metadataService is MetadataServiceImpl) {
                val allPayloads = metadataService.getAllPayloads()
                val videos = allPayloads.filterIsInstance<VaultItemPayload.Video>()
                _allVideos.value = videos
            }
        }
    }

    fun setTabMode(mode: VideoTabMode) {
        _tabMode.value = mode
        clearSelection()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: VideoSortOption) {
        _sortOption.value = option
    }

    fun setFilterOption(option: VideoFilterOption) {
        _filterOption.value = option
    }

    fun setCollectionFilter(collection: String?) {
        _selectedCollectionFilter.value = collection
    }

    fun toggleGridView(isGrid: Boolean) {
        _isGridView.value = isGrid
    }

    fun showStatisticsDialog() {
        _isStatisticsVisible.value = true
        auditLogService?.let {
            viewModelScope.launch {
                it.logEvent(
                    eventType = AuditEventType.VIDEO_STATISTICS_VIEWED,
                    description = "Viewed Video Vault statistics dashboard",
                    severity = AuditLogSeverity.INFO
                )
            }
        }
    }

    fun hideStatisticsDialog() {
        _isStatisticsVisible.value = false
    }

    // Selection Controls
    fun toggleSelection(itemId: String) {
        val current = _selectedItemIds.value.toMutableSet()
        if (current.contains(itemId)) current.remove(itemId) else current.add(itemId)
        _selectedItemIds.value = current
    }

    fun clearSelection() {
        _selectedItemIds.value = emptySet()
    }

    // Import Pipeline
    fun importVideos(context: Context, uris: List<Uri>, collectionName: String = "Personal") {
        viewModelScope.launch {
            _importProgress.value = VideoImportProgress(
                totalCount = uris.size,
                processedCount = 0,
                currentFileName = "Preparing video files...",
                importedItems = emptyList()
            )

            val importedList = mutableListOf<VaultItemPayload.Video>()
            val failedList = mutableListOf<String>()
            var dupCount = 0

            videoImportService.batchImportVideos(
                context = context,
                uris = uris,
                collectionName = collectionName,
                onProgress = { processed, total, currentName ->
                    _importProgress.value = _importProgress.value?.copy(
                        processedCount = processed,
                        totalCount = total,
                        currentFileName = currentName
                    )
                }
            ).forEach { result ->
                when (result) {
                    is VideoImportResult.Success -> importedList.add(result.itemPayload)
                    is VideoImportResult.Duplicate -> dupCount++
                    is VideoImportResult.Error -> failedList.add(result.reason)
                }
            }

            refreshVideos()

            _importProgress.value = _importProgress.value?.copy(
                isFinished = true,
                importedItems = importedList,
                duplicatesCount = dupCount,
                failedItems = failedList
            )
        }
    }

    fun dismissImportProgress() {
        _importProgress.value = null
    }

    // Single Actions
    fun toggleFavorite(payload: VaultItemPayload.Video) {
        viewModelScope.launch {
            val updated = payload.copy(metadata = payload.metadata.copy(isFavorite = !payload.metadata.isFavorite))
            if (metadataService is MetadataServiceImpl) {
                metadataService.saveMetadataWithPayload(updated)
                refreshVideos()
                auditLogService?.logEvent(
                    eventType = if (updated.metadata.isFavorite) AuditEventType.VIDEO_FAVORITED else AuditEventType.VIDEO_VIEWED,
                    description = "Toggled favorite status for video '${payload.metadata.displayName}'",
                    severity = AuditLogSeverity.INFO
                )
            }
        }
    }

    fun togglePin(payload: VaultItemPayload.Video) {
        viewModelScope.launch {
            val updated = payload.copy(metadata = payload.metadata.copy(isPinned = !payload.metadata.isPinned))
            if (metadataService is MetadataServiceImpl) {
                metadataService.saveMetadataWithPayload(updated)
                refreshVideos()
                auditLogService?.logEvent(
                    eventType = AuditEventType.VIDEO_PINNED,
                    description = "Toggled pin status for video '${payload.metadata.displayName}'",
                    severity = AuditLogSeverity.INFO
                )
            }
        }
    }

    fun updateVideoCollection(payload: VaultItemPayload.Video, newCollection: String) {
        viewModelScope.launch {
            val updated = payload.copy(metadata = payload.metadata.copy(notes = newCollection))
            if (metadataService is MetadataServiceImpl) {
                metadataService.saveMetadataWithPayload(updated)
                refreshVideos()
            }
        }
    }

    fun addVideoLabel(payload: VaultItemPayload.Video, labelName: String) {
        viewModelScope.launch {
            val tags = payload.metadata.tags.toMutableList()
            if (tags.none { it.name.equals(labelName, ignoreCase = true) }) {
                tags.add(VaultTag(id = UUID.randomUUID().toString(), name = labelName))
                val updated = payload.copy(metadata = payload.metadata.copy(tags = tags))
                if (metadataService is MetadataServiceImpl) {
                    metadataService.saveMetadataWithPayload(updated)
                    refreshVideos()
                }
            }
        }
    }

    fun removeVideoLabel(payload: VaultItemPayload.Video, tagId: String) {
        viewModelScope.launch {
            val tags = payload.metadata.tags.filterNot { it.id == tagId }
            val updated = payload.copy(metadata = payload.metadata.copy(tags = tags))
            if (metadataService is MetadataServiceImpl) {
                metadataService.saveMetadataWithPayload(updated)
                refreshVideos()
            }
        }
    }

    // Bulk Operations
    fun bulkPinSelected(isPinned: Boolean) {
        viewModelScope.launch {
            val selected = _allVideos.value.filter { _selectedItemIds.value.contains(it.metadata.id) }
            selected.forEach { vid ->
                val updated = vid.copy(metadata = vid.metadata.copy(isPinned = isPinned))
                if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
            }
            refreshVideos()
            clearSelection()
        }
    }

    fun bulkFavoriteSelected(isFavorite: Boolean) {
        viewModelScope.launch {
            val selected = _allVideos.value.filter { _selectedItemIds.value.contains(it.metadata.id) }
            selected.forEach { vid ->
                val updated = vid.copy(metadata = vid.metadata.copy(isFavorite = isFavorite))
                if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
            }
            refreshVideos()
            clearSelection()
        }
    }

    fun bulkSetCollectionSelected(collection: String) {
        viewModelScope.launch {
            val selected = _allVideos.value.filter { _selectedItemIds.value.contains(it.metadata.id) }
            selected.forEach { vid ->
                val updated = vid.copy(metadata = vid.metadata.copy(notes = collection))
                if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
            }
            refreshVideos()
            clearSelection()
        }
    }

    fun bulkAddLabelSelected(labelName: String) {
        viewModelScope.launch {
            val selected = _allVideos.value.filter { _selectedItemIds.value.contains(it.metadata.id) }
            selected.forEach { vid ->
                val tags = vid.metadata.tags.toMutableList()
                if (tags.none { it.name.equals(labelName, ignoreCase = true) }) {
                    tags.add(VaultTag(id = UUID.randomUUID().toString(), name = labelName))
                    val updated = vid.copy(metadata = vid.metadata.copy(tags = tags))
                    if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
                }
            }
            refreshVideos()
            clearSelection()
        }
    }

    fun requestConfirmation(type: VideoConfirmationType) {
        _confirmationDialog.value = type
    }

    fun dismissConfirmationDialog() {
        _confirmationDialog.value = null
    }

    fun confirmMoveToTrash(items: List<VaultItemPayload.Video>) {
        viewModelScope.launch {
            items.forEach { vid ->
                if (trashService != null) {
                    trashService.moveToTrash(vid.metadata.id)
                } else {
                    val updated = vid.copy(metadata = vid.metadata.copy(status = VaultItemStatus.TRASHED))
                    if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
                }
                auditLogService?.logEvent(
                    eventType = AuditEventType.VIDEO_DELETED,
                    description = "Moved video '${vid.metadata.displayName}' to Secure Trash",
                    severity = AuditLogSeverity.WARNING
                )
            }
            refreshVideos()
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun confirmRestore(items: List<VaultItemPayload.Video>) {
        viewModelScope.launch {
            items.forEach { vid ->
                if (trashService != null) {
                    trashService.restoreFromTrash(vid.metadata.id)
                } else {
                    val updated = vid.copy(metadata = vid.metadata.copy(status = VaultItemStatus.ACTIVE))
                    if (metadataService is MetadataServiceImpl) metadataService.saveMetadataWithPayload(updated)
                }
                auditLogService?.logEvent(
                    eventType = AuditEventType.VIDEO_RESTORED,
                    description = "Restored video '${vid.metadata.displayName}' to Active Vault",
                    severity = AuditLogSeverity.INFO
                )
            }
            refreshVideos()
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun confirmPermanentDelete(items: List<VaultItemPayload.Video>) {
        viewModelScope.launch {
            items.forEach { vid ->
                if (trashService != null) {
                    trashService.permanentlyDelete(vid.metadata.id)
                } else {
                    storageService.deletePayload(vid.metadata.id)
                    if (metadataService is MetadataServiceImpl) {
                        metadataService.deleteMetadata(vid.metadata.id)
                    }
                }
                thumbnailService.invalidateThumbnail(vid.metadata.id)
                auditLogService?.logEvent(
                    eventType = AuditEventType.VIDEO_DELETED,
                    description = "Permanently purged video '${vid.metadata.displayName}' from encrypted storage",
                    severity = AuditLogSeverity.CRITICAL
                )
            }
            refreshVideos()
            clearSelection()
            dismissConfirmationDialog()
        }
    }

    fun registerActivePlayerCleanup(cleanup: (() -> Unit)?) {
        activePlayerCleanup = cleanup
    }

    fun openVideoPlayer(payload: VaultItemPayload.Video) {
        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            closeVideoPlayer()
            return
        }
        _activePlayingItem.value = payload
    }

    fun closeVideoPlayer() {
        _activePlayingItem.value = null
        val cleanup = activePlayerCleanup
        activePlayerCleanup = null
        cleanup?.invoke()
    }

    override fun onCleared() {
        super.onCleared()
        closeVideoPlayer()
    }

    fun exportVideo(context: Context, payload: VaultItemPayload.Video) {
        viewModelScope.launch {
            if (exportService != null) {
                exportService.exportItem(
                    itemId = payload.metadata.id,
                    destination = com.example.data.storage.model.ExportDestination(
                        mode = com.example.data.storage.model.ExportDestinationMode.TEMPORARY_CACHE
                    )
                )
                auditLogService?.logEvent(
                    eventType = AuditEventType.VIDEO_EXPORTED,
                    description = "Exported video '${payload.metadata.displayName}'",
                    severity = AuditLogSeverity.WARNING
                )
            }
        }
    }

    private fun getResLabel(width: Int, height: Int): String {
        val maxDim = maxOf(width, height)
        val minDim = minOf(width, height)
        return when {
            maxDim >= 3840 || minDim >= 2160 -> "4K Ultra HD"
            maxDim >= 2560 || minDim >= 1440 -> "2K Quad HD"
            maxDim >= 1920 || minDim >= 1080 -> "1080p Full HD"
            maxDim >= 1280 || minDim >= 720 -> "720p HD"
            else -> "Standard Def (SD)"
        }
    }

    class Factory(private val context: Context) : androidx.lifecycle.ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = com.example.data.storage.db.VaultDatabase.getInstance(context.applicationContext)
            val vaultDao = db.vaultDao()
            val auditDao = db.auditLogDao()

            val encryptionService = com.example.data.storage.impl.EncryptionServiceImpl()
            val storageService = com.example.data.storage.impl.StorageServiceImpl(context.applicationContext)
            val metadataService = com.example.data.storage.impl.MetadataServiceImpl(vaultDao)
            val integrityService = com.example.data.storage.impl.IntegrityServiceImpl(storageService, metadataService)
            val appContext = context.applicationContext
            val syncCoordinator = com.example.data.webvault.WebVaultSyncCoordinator.getInstance(appContext)
            val thumbnailService = com.example.data.storage.impl.ThumbnailServiceImpl(appContext, encryptionService)
            val trashService = com.example.data.storage.impl.TrashServiceImpl(
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                syncListener = syncCoordinator.asTrashSyncListener()
            )
            val auditLogService = com.example.data.storage.impl.AuditLogServiceImpl(auditDao)
            val exportService = com.example.data.storage.impl.ExportServiceImpl(appContext, storageService, encryptionService, metadataService)

            val videoImportService = com.example.data.vault.video.VideoImportServiceImpl(
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                integrityService = integrityService,
                thumbnailService = thumbnailService,
                auditLogService = auditLogService,
                webVaultSyncCoordinator = syncCoordinator
            )

            return VideoVaultViewModel(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                thumbnailService = thumbnailService,
                videoImportService = videoImportService,
                trashService = trashService,
                exportService = exportService,
                auditLogService = auditLogService,
                sessionManager = SessionManager.getInstance(context.applicationContext)
            ) as T
        }
    }
}

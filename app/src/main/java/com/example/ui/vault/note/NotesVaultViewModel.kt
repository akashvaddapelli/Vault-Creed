package com.example.ui.vault.note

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
import com.example.data.vault.note.NoteImportService
import com.example.data.vault.note.NoteImportServiceImpl
import com.example.data.vault.note.ReadingTimeCalculator
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.note.model.NoteVersion
import com.example.security.SessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class NoteSortOption(val displayName: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    TITLE_AZ("Title A-Z"),
    TITLE_ZA("Title Z-A"),
    SIZE("Note Size"),
    READING_TIME("Reading Time")
}

enum class NoteFilterOption(val displayName: String) {
    ALL("All Notes"),
    FAVORITES("Favorites"),
    PINNED("Pinned Only"),
    RECENTLY_EDITED("Recently Edited"),
    RECENTLY_CREATED("Recently Created"),
    LARGER_NOTES("Largest Notes (>5KB)")
}

data class NotesVaultStatistics(
    val totalCount: Int = 0,
    val totalCharacters: Long = 0L,
    val totalWords: Long = 0L,
    val totalReadingTimeMinutes: Int = 0,
    val favoritesCount: Int = 0,
    val pinnedCount: Int = 0,
    val averageLengthWords: Double = 0.0,
    val largestNotes: List<BaseVaultItem> = emptyList()
)

class NotesVaultViewModel(
    val noteImportService: NoteImportService,
    val storageRepository: StorageRepository,
    val vaultDao: VaultDao,
    val metadataService: MetadataService,
    val storageService: StorageService,
    val trashService: TrashService,
    val exportService: ExportService,
    val encryptionService: EncryptionService,
    val integrityService: IntegrityService,
    val auditLogService: AuditLogService? = null,
    val sessionManager: SessionManager? = null
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(NoteSortOption.NEWEST)
    val sortOption = _sortOption.asStateFlow()

    private val _filterOption = MutableStateFlow(NoteFilterOption.ALL)
    val filterOption = _filterOption.asStateFlow()

    private val _selectedNoteId = MutableStateFlow<String?>(null)
    val selectedNoteId = _selectedNoteId.asStateFlow()

    private val _activeNoteContent = MutableStateFlow<NoteContentPayload?>(null)
    val activeNoteContent = _activeNoteContent.asStateFlow()

    private val _statistics = MutableStateFlow(NotesVaultStatistics())
    val statistics = _statistics.asStateFlow()

    private val _isTrashMode = MutableStateFlow(false)
    val isTrashMode = _isTrashMode.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _noteWordCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val noteWordCounts: StateFlow<Map<String, Int>> = _noteWordCounts.asStateFlow()

    private var noteLoadJob: Job? = null
    @Volatile
    private var activeNoteGeneration: Long = 0L

    // Observed items from metadata index layer
    val notes: StateFlow<List<BaseVaultItem>> = combine(
        combine(
            storageRepository.observeItemsByCategory(VaultCategoryType.NOTES),
            _noteWordCounts
        ) { rawItems, wordCounts -> rawItems to wordCounts },
        _searchQuery,
        _sortOption,
        _filterOption,
        _isTrashMode
    ) { (rawItems, wordCounts), query, sort, filter, isTrash ->
        val statusFilter = if (isTrash) VaultItemStatus.TRASHED else VaultItemStatus.ACTIVE
        var filtered = rawItems.filter { it.status == statusFilter && !it.isVersionSnapshot }

        // Metadata Search
        if (query.isNotBlank()) {
            filtered = filtered.filter { it.matchesMetadataQuery(query) }
        }

        // Apply visual category filter
        filtered = when (filter) {
            NoteFilterOption.ALL -> filtered
            NoteFilterOption.FAVORITES -> filtered.filter { it.isFavorite }
            NoteFilterOption.PINNED -> filtered.filter { it.isPinned }
            NoteFilterOption.RECENTLY_EDITED -> filtered.sortedByDescending { it.modifiedAt }
            NoteFilterOption.RECENTLY_CREATED -> filtered.sortedByDescending { it.createdAt }
            NoteFilterOption.LARGER_NOTES -> filtered.filter { it.sizeBytes > 5120 } // > 5 KB
        }

        // Apply Sorting while keeping pinned notes first
        val baseComparator: Comparator<BaseVaultItem> = when (sort) {
            NoteSortOption.NEWEST -> compareByDescending { it.modifiedAt }
            NoteSortOption.OLDEST -> compareBy { it.modifiedAt }
            NoteSortOption.TITLE_AZ -> compareBy { it.title.lowercase() }
            NoteSortOption.TITLE_ZA -> compareByDescending { it.title.lowercase() }
            NoteSortOption.SIZE -> compareByDescending { it.sizeBytes }
            NoteSortOption.READING_TIME -> compareByDescending<BaseVaultItem> { wordCounts[it.id] ?: 0 }
                .thenByDescending { it.sizeBytes }
        }

        filtered.sortedWith(
            compareByDescending<BaseVaultItem> { it.isPinned }.then(baseComparator)
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        if (sessionManager != null) {
            combine(
                sessionManager.isApplicationSessionActive,
                sessionManager.isVaultSessionActive
            ) { appActive, vaultActive -> appActive && vaultActive }
                .distinctUntilChanged()
                .onEach { active ->
                    if (!active) {
                        purgeSessionMemory()
                    }
                }
                .launchIn(viewModelScope)
        }

        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                trashService.applyRetentionPolicy(
                    com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                )
            }
            storageRepository.observeItemsByCategory(VaultCategoryType.NOTES).collect { items ->
                val counts = mutableMapOf<String, Int>()
                items.filterNot { it.isVersionSnapshot }.forEach { item ->
                    val payload = storageRepository.getItemPayload(item.id).getOrNull() as? VaultItemPayload.Note
                    val words = when {
                        payload == null -> 0
                        payload.wordCount > 0 -> payload.wordCount
                        payload.characterCount > 0 -> maxOf(1, payload.characterCount / 5)
                        else -> 0
                    }
                    counts[item.id] = words
                }
                _noteWordCounts.value = counts
            }
        }

        // Trigger automated statistics update whenever notes list refreshes
        viewModelScope.launch(Dispatchers.Default) {
            notes.collect { list ->
                calculateStats(list)
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: NoteSortOption) {
        _sortOption.value = option
    }

    fun setFilterOption(option: NoteFilterOption) {
        _filterOption.value = option
    }

    fun setTrashMode(enabled: Boolean) {
        _isTrashMode.value = enabled
    }

    fun startNewNote() {
        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            purgeSessionMemory()
            return
        }
        activeNoteGeneration++
        noteLoadJob?.cancel()
        noteLoadJob = null
        _selectedNoteId.value = null
        _isLoading.value = false
        _activeNoteContent.value = NoteContentPayload(
            markdownContent = "",
            plainTextContent = "",
            wordCount = 0,
            readingTimeEstimate = ReadingTimeCalculator.formatReadingTime(0)
        )
    }

    // Ephemeral Decryption of Selected Note Content
    fun selectNote(noteId: String?) {
        activeNoteGeneration++
        noteLoadJob?.cancel()
        noteLoadJob = null

        if (noteId == null) {
            purgeSessionMemory()
            return
        }

        if (sessionManager != null && (!sessionManager.isApplicationSessionActive.value || !sessionManager.isVaultSessionActive.value)) {
            purgeSessionMemory()
            return
        }

        _selectedNoteId.value = noteId
        val generation = activeNoteGeneration
        val startingVaultSessionId = sessionManager?.getVaultSessionId()

        noteLoadJob = viewModelScope.launch(Dispatchers.IO) {
            fun isSessionLocked(): Boolean =
                sessionManager != null && (
                    !sessionManager.isApplicationSessionActive.value ||
                        !sessionManager.isVaultSessionActive.value ||
                        sessionManager.getVaultSessionId() != startingVaultSessionId
                    )

            fun isStale(): Boolean =
                !isActive || generation != activeNoteGeneration || _selectedNoteId.value != noteId || isSessionLocked()

            _isLoading.value = true
            try {
                val result = storageRepository.getItemRawBytes(noteId)
                if (isStale()) {
                    if (result.isSuccess) {
                        result.getOrThrow().fill(0)
                    }
                    if (isSessionLocked()) {
                        purgeSessionMemory()
                    }
                    return@launch
                }
                if (result.isSuccess) {
                    val bytes = result.getOrThrow()
                    val payload: NoteContentPayload? = try {
                        if (isStale()) {
                            null
                        } else {
                            val jsonStr = String(bytes, Charsets.UTF_8)
                            NoteContentPayload.fromJsonString(jsonStr)
                        }
                    } finally {
                        bytes.fill(0) // Wipe buffer before publishing or logging
                    }

                    if (isStale() || payload == null) {
                        if (isSessionLocked()) {
                            purgeSessionMemory()
                        }
                        return@launch
                    }

                    _activeNoteContent.value = payload

                    auditLogService?.logEvent(
                        eventType = AuditEventType.NOTE_VIEWED,
                        description = "Opened note ID: $noteId",
                        severity = AuditLogSeverity.INFO
                    )
                } else {
                    if (!isStale()) {
                        _activeNoteContent.value = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isStale()) {
                    _activeNoteContent.value = null
                }
            } finally {
                if (generation == activeNoteGeneration) {
                    _isLoading.value = false
                }
            }
        }
    }

    fun purgeSessionMemory() {
        activeNoteGeneration++
        noteLoadJob?.cancel()
        noteLoadJob = null
        _selectedNoteId.value = null
        _activeNoteContent.value = null
        _isLoading.value = false
    }

    private fun purgeActiveNoteContent() {
        _activeNoteContent.value = null
    }

    // Save or update active note
    fun saveNote(
        title: String,
        markdownContent: String,
        colorAccent: String,
        reminderPlaceholder: String?,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>,
        modificationSummary: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            val currentId = _selectedNoteId.value
            val currentPayload = _activeNoteContent.value

            val notePayload = NoteContentPayload(
                markdownContent = markdownContent,
                plainTextContent = stripMarkdown(markdownContent),
                wordCount = 0, // Recalculated by service
                readingTimeEstimate = "",
                colorAccent = colorAccent,
                reminderPlaceholder = reminderPlaceholder,
                versions = currentPayload?.versions ?: emptyList()
            )

            val result = if (currentId == null) {
                noteImportService.createNote(
                    title = title,
                    contentPayload = notePayload,
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    tags = tags
                )
            } else {
                noteImportService.updateNote(
                    itemId = currentId,
                    title = title,
                    contentPayload = notePayload,
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    tags = tags,
                    modificationSummary = modificationSummary
                )
            }

            if (result.isSuccess) {
                val savedItem = result.getOrThrow()
                selectNote(savedItem.id)
            }
            _isLoading.value = false
        }
    }

    // Version Restoration
    fun restoreVersion(version: NoteVersion) {
        val currentId = _selectedNoteId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _isLoading.value = true
            try {
                // Read historical version bytes from the unique ref ID
                val versionBytesResult = storageRepository.getItemRawBytes(version.encryptedContentRef)
                if (versionBytesResult.isSuccess) {
                    val versionBytes = versionBytesResult.getOrThrow()
                    // History files store the plain note payload string
                    val fullPayloadString = String(versionBytes, Charsets.UTF_8)
                    versionBytes.fill(0) // Clear buffer

                    val historicalPayload = NoteContentPayload.fromJsonString(fullPayloadString)

                    // Overwrite main note with historical contents, preserving version records
                    val parentMeta = metadataService.getMetadata(currentId).getOrNull()
                    if (parentMeta != null) {
                        saveNote(
                            title = parentMeta.title,
                            markdownContent = historicalPayload.markdownContent,
                            colorAccent = historicalPayload.colorAccent,
                            reminderPlaceholder = historicalPayload.reminderPlaceholder,
                            isFavorite = parentMeta.isFavorite,
                            isPinned = parentMeta.isPinned,
                            tags = parentMeta.tags,
                            modificationSummary = "Restored to Version ${version.versionNumber}"
                        )
                        auditLogService?.logEvent(
                            eventType = AuditEventType.NOTE_VERSION_RESTORED,
                            description = "Restored note to version ${version.versionNumber}",
                            severity = AuditLogSeverity.INFO
                        )
                    }
                }
            } catch (_: Exception) {}
            _isLoading.value = false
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

    fun moveNoteToTrash(noteId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            storageRepository.deleteItem(noteId)
            auditLogService?.logEvent(
                eventType = AuditEventType.NOTE_DELETED,
                description = "Moved note ID: $noteId to Secure Trash",
                severity = AuditLogSeverity.INFO
            )
            if (_selectedNoteId.value == noteId) {
                selectNote(null)
            }
        }
    }

    fun restoreNoteFromTrash(noteId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            trashService.restoreFromTrash(noteId)
            auditLogService?.logEvent(
                eventType = AuditEventType.NOTE_RESTORED,
                description = "Restored note ID: $noteId from Trash",
                severity = AuditLogSeverity.INFO
            )
        }
    }

    fun deleteNotePermanently(noteId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // First read note contents to purge versions
            val bytesRes = storageRepository.getItemRawBytes(noteId)
            if (bytesRes.isSuccess) {
                val bytes = bytesRes.getOrThrow()
                val json = NoteContentPayload.fromJsonString(String(bytes))
                bytes.fill(0)
                // Delete version references from storage and metadata index
                json.versions.forEach { version ->
                    trashService.permanentlyDelete(version.encryptedContentRef)
                }
            }
            trashService.permanentlyDelete(noteId)
            auditLogService?.logEvent(
                eventType = AuditEventType.NOTE_DELETED,
                description = "Permanently deleted note: $noteId",
                severity = AuditLogSeverity.WARNING
            )
            if (_selectedNoteId.value == noteId) {
                selectNote(null)
            }
        }
    }

    fun importNoteFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            noteImportService.importNoteFromUri(uri).collect { state ->
                // Visual progress handled inside VM or view
            }
        }
    }

    private fun calculateStats(list: List<BaseVaultItem>) {
        if (list.isEmpty()) {
            _statistics.value = NotesVaultStatistics()
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            var totalCount = 0
            var totalChars = 0L
            var totalWords = 0L
            var totalReadingTime = 0
            var favorites = 0
            var pinned = 0
            val largestNotesList = list.sortedByDescending { it.sizeBytes }.take(5)

            list.forEach { item ->
                totalCount++
                if (item.isFavorite) favorites++
                if (item.isPinned) pinned++
                
                // Get payload to extract statistics details
                val payloadResult = storageRepository.getItemPayload(item.id)
                if (payloadResult.isSuccess) {
                    val payload = payloadResult.getOrThrow() as? VaultItemPayload.Note
                    if (payload != null) {
                        totalChars += payload.characterCount
                        val words = when {
                            payload.wordCount > 0 -> payload.wordCount
                            payload.characterCount > 0 -> maxOf(1, payload.characterCount / 5)
                            else -> 0
                        }
                        totalWords += words
                        totalReadingTime += ReadingTimeCalculator.readingTimeMinutes(words)
                    }
                }
            }

            _statistics.value = NotesVaultStatistics(
                totalCount = totalCount,
                totalCharacters = totalChars,
                totalWords = totalWords,
                totalReadingTimeMinutes = totalReadingTime,
                favoritesCount = favorites,
                pinnedCount = pinned,
                averageLengthWords = if (totalCount > 0) (totalWords.toDouble() / totalCount) else 0.0,
                largestNotes = largestNotesList
            )
        }
    }

    private fun stripMarkdown(markdown: String): String {
        return markdown
            .replace("#+\\s+".toRegex(), "") // Headers
            .replace("\\*\\*|__|\\*|_|~~|`".toRegex(), "") // Formatting characters
            .replace("\\[(.*?)\\]\\((.*?)\\)".toRegex(), "$1") // Links
            .replace("!\\[(.*?)\\]\\((.*?)\\)".toRegex(), "") // Images
            .replace(">\\s+".toRegex(), "") // Quotes
            .trim()
    }

    override fun onCleared() {
        super.onCleared()
        purgeSessionMemory()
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

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService,
                onItemSaved = { item -> syncCoordinator.enqueueUpload(item.id) }
            )

            val noteImportService: NoteImportService = NoteImportServiceImpl(
                context = context.applicationContext,
                storageRepository = storageRepository,
                metadataService = metadataService,
                encryptionService = encryptionService,
                auditLogService = auditLogService
            )

            return NotesVaultViewModel(
                noteImportService = noteImportService,
                storageRepository = storageRepository,
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = SessionManager.getInstance(context.applicationContext)
            ) as T
        }
    }
}

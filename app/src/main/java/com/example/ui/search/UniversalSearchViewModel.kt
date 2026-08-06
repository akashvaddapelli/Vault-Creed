package com.example.ui.search

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.note.model.NoteContentPayload
import com.example.security.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Locale

enum class GlobalSortOption(val displayName: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    ALPHABETICAL("Alphabetical A-Z"),
    RECENTLY_VIEWED("Recently Viewed"),
    FAVORITES_FIRST("Favorites First"),
    LARGEST("Largest Size"),
    SMALLEST("Smallest Size"),
    CATEGORY("Group By Category")
}

data class SearchFilters(
    val selectedCategory: VaultCategoryType? = null,
    val isFavoriteOnly: Boolean = false,
    val isPinnedOnly: Boolean = false,
    val selectedTag: String? = null,
    val selectedSecurityVersion: Int? = null,
    val minSizeBytes: Long? = null,
    val maxSizeBytes: Long? = null,
    val createdAfterTimestamp: Long? = null,
    val modifiedAfterTimestamp: Long? = null,
    val isRecentlyViewedOnly: Boolean = false,
    val isRecentlyImportedOnly: Boolean = false
)

class UniversalSearchViewModel(
    private val storageRepository: StorageRepository,
    private val metadataService: MetadataService,
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager,
    private val auditLogService: AuditLogService? = null
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _filters = MutableStateFlow(SearchFilters())
    val filters = _filters.asStateFlow()

    private val _sortOption = MutableStateFlow(GlobalSortOption.NEWEST)
    val sortOption = _sortOption.asStateFlow()

    private val _enableContentSearchForNotes = MutableStateFlow(false)
    val enableContentSearchForNotes = _enableContentSearchForNotes.asStateFlow()

    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    val recentSearches = _recentSearches.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    // Cache of decrypted notes content for the active session to speed up content search
    private val notesContentCache = mutableMapOf<String, String>()

    init {
        loadRecentSearches()
    }

    // All active items across all categories
    private val allActiveItems: Flow<List<BaseVaultItem>> = combine(
        metadataService.observeMetadataByCategory(VaultCategoryType.IMAGES),
        metadataService.observeMetadataByCategory(VaultCategoryType.VIDEOS),
        metadataService.observeMetadataByCategory(VaultCategoryType.DOCUMENTS),
        metadataService.observeMetadataByCategory(VaultCategoryType.PASSWORDS),
        metadataService.observeMetadataByCategory(VaultCategoryType.NOTES),
        metadataService.observeMetadataByCategory(VaultCategoryType.EMAILS)
    ) { arrays ->
        arrays.flatMap { it.toList() }
    }

    val searchResults: StateFlow<Map<VaultCategoryType, List<BaseVaultItem>>> = combine(
        allActiveItems,
        _searchQuery,
        _filters,
        _sortOption,
        _enableContentSearchForNotes
    ) { items, query, filters, sort, contentSearchNotes ->
        _isLoading.value = true
        val resultList = mutableListOf<BaseVaultItem>()

        for (item in items) {
            // 1. Basic Metadata Query Filtering
            val matchesQuery = if (query.isBlank()) {
                true
            } else {
                val matchesMeta = item.matchesMetadataQuery(query)

                if (!matchesMeta && contentSearchNotes && item.category == VaultCategoryType.NOTES && sessionManager.isVaultSessionActive.value) {
                    // Ephemerally search decrypted notes content
                    val content = getOrDecryptNoteContent(item.id)
                    content.contains(query, ignoreCase = true)
                } else {
                    matchesMeta
                }
            }

            if (!matchesQuery) continue

            // 2. Advanced Filtering
            if (filters.selectedCategory != null && item.category != filters.selectedCategory) continue
            if (filters.isFavoriteOnly && !item.isFavorite) continue
            if (filters.isPinnedOnly && !item.isPinned) continue
            if (filters.selectedTag != null && !item.tags.any { it.name == filters.selectedTag }) continue
            if (filters.selectedSecurityVersion != null && item.securityProfileVersion != filters.selectedSecurityVersion) continue
            if (filters.minSizeBytes != null && item.sizeBytes < filters.minSizeBytes) continue
            if (filters.maxSizeBytes != null && item.sizeBytes > filters.maxSizeBytes) continue
            if (filters.createdAfterTimestamp != null && item.createdAt < filters.createdAfterTimestamp) continue
            if (filters.modifiedAfterTimestamp != null && item.modifiedAt < filters.modifiedAfterTimestamp) continue
            
            // Recently Viewed: viewed within last 24 hours or lastOpenedAt is present
            if (filters.isRecentlyViewedOnly && (item.lastOpenedAt == null || item.lastOpenedAt == 0L)) continue
            // Recently Imported: created within last 3 days
            val threeDaysAgo = System.currentTimeMillis() - (3 * 24 * 60 * 60 * 1000L)
            if (filters.isRecentlyImportedOnly && item.createdAt < threeDaysAgo) continue

            resultList.add(item)
        }

        // 3. Global Sorting
        val sortedList = when (sort) {
            GlobalSortOption.NEWEST -> resultList.sortedByDescending { it.modifiedAt }
            GlobalSortOption.OLDEST -> resultList.sortedBy { it.modifiedAt }
            GlobalSortOption.ALPHABETICAL -> resultList.sortedBy { it.title.lowercase(Locale.ROOT) }
            GlobalSortOption.RECENTLY_VIEWED -> resultList.sortedByDescending { it.lastOpenedAt ?: 0L }
            GlobalSortOption.FAVORITES_FIRST -> resultList.sortedWith(compareByDescending<BaseVaultItem> { it.isFavorite }.thenByDescending { it.modifiedAt })
            GlobalSortOption.LARGEST -> resultList.sortedByDescending { it.sizeBytes }
            GlobalSortOption.SMALLEST -> resultList.sortedBy { it.sizeBytes }
            GlobalSortOption.CATEGORY -> resultList.sortedBy { it.category.name }
        }

        _isLoading.value = false
        
        // Log search activity if query is non-empty and has changed
        if (query.isNotBlank()) {
            auditLogService?.logEvent(
                eventType = AuditEventType.SEARCH_PERFORMED,
                description = "Universal Search for: \"$query\" returned ${sortedList.size} results",
                severity = AuditLogSeverity.INFO
            )
        }

        sortedList.groupBy { it.category }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private suspend fun getOrDecryptNoteContent(noteId: String): String {
        notesContentCache[noteId]?.let { return it }
        return try {
            val bytesResult = storageRepository.getItemRawBytes(noteId)
            if (bytesResult.isSuccess) {
                val bytes = bytesResult.getOrThrow()
                val jsonStr = String(bytes, Charsets.UTF_8)
                bytes.fill(0) // Secure clear
                val payload = NoteContentPayload.fromJsonString(jsonStr)
                val text = payload.plainTextContent + " " + payload.markdownContent
                notesContentCache[noteId] = text
                text
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setFilters(filters: SearchFilters) {
        _filters.value = filters
    }

    fun setSortOption(option: GlobalSortOption) {
        _sortOption.value = option
    }

    fun setEnableContentSearchForNotes(enable: Boolean) {
        _enableContentSearchForNotes.value = enable
        if (!enable) {
            notesContentCache.clear()
        }
    }

    // Recent Searches Management
    fun addRecentSearch(query: String) {
        if (query.isBlank()) return
        val current = loadRecentSearchEntries().toMutableList()
        current.removeAll { it.query.equals(query, ignoreCase = true) }
        current.add(0, RecentSearchEntry(query, System.currentTimeMillis()))
        val updated = current.take(50) // Max 50 entries
        saveRecentSearchEntries(updated)
        _recentSearches.value = updated.map { it.query }
    }

    fun removeRecentSearch(query: String) {
        val current = loadRecentSearchEntries().toMutableList()
        current.removeAll { it.query.equals(query, ignoreCase = true) }
        saveRecentSearchEntries(current)
        _recentSearches.value = current.map { it.query }
    }

    fun clearRecentSearches() {
        _recentSearches.value = emptyList()
        saveRecentSearchEntries(emptyList())
    }

    private data class RecentSearchEntry(val query: String, val timestamp: Long)

    private fun loadRecentSearchEntries(): List<RecentSearchEntry> {
        val list = mutableListOf<RecentSearchEntry>()
        try {
            val jsonStr = securityPreferences.recentSearchesJson
            val array = JSONArray(jsonStr)
            val now = System.currentTimeMillis()
            val thirtyDaysMs = 30L * 24 * 60 * 60 * 1000

            for (i in 0 until array.length()) {
                val element = array.get(i)
                if (element is org.json.JSONObject) {
                    val query = element.getString("query")
                    val timestamp = element.getLong("timestamp")
                    if (now - timestamp <= thirtyDaysMs) {
                        list.add(RecentSearchEntry(query, timestamp))
                    }
                } else if (element is String) {
                    list.add(RecentSearchEntry(element, now))
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun saveRecentSearchEntries(entries: List<RecentSearchEntry>) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val array = JSONArray()
                entries.forEach { entry ->
                    val obj = org.json.JSONObject()
                    obj.put("query", entry.query)
                    obj.put("timestamp", entry.timestamp)
                    array.put(obj)
                }
                securityPreferences.recentSearchesJson = array.toString()
            } catch (_: Exception) {}
        }
    }

    private fun loadRecentSearches() {
        viewModelScope.launch(Dispatchers.IO) {
            val entries = loadRecentSearchEntries()
            val now = System.currentTimeMillis()
            val thirtyDaysMs = 30L * 24 * 60 * 60 * 1000
            val activeEntries = entries.filter { now - it.timestamp <= thirtyDaysMs }.take(50)
            if (activeEntries.size < entries.size) {
                saveRecentSearchEntries(activeEntries)
            }
            _recentSearches.value = activeEntries.map { it.query }
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val vaultDao = db.vaultDao()
            val auditDao = db.auditLogDao()

            val encryptionService = EncryptionServiceImpl()
            val storageService = StorageServiceImpl(context.applicationContext)
            val metadataService = MetadataServiceImpl(vaultDao)
            val integrityService = IntegrityServiceImpl(storageService, metadataService)
            val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
            val auditLogService = AuditLogServiceImpl(auditDao)

            val storageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService
            )

            val securityPreferences = SecurityPreferences(context.applicationContext)
            val sessionManager = SessionManager.getInstance(context.applicationContext)

            return UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = auditLogService
            ) as T
        }
    }
}

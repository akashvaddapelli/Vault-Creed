package com.example.ui.search

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.db.SensitiveMetadataCrypto
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultLegacyClassifier
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.model.VaultItemPayload
import com.example.data.vault.email.model.EmailContentPayload
import com.example.data.vault.note.model.NoteContentPayload
import com.example.security.SessionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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

sealed class SearchNavigationDecision {
    data class Authorized(val item: BaseVaultItem) : SearchNavigationDecision()
    data object RequiresVaultPin : SearchNavigationDecision()
    data object RequiresAppAuth : SearchNavigationDecision()
}

@OptIn(ExperimentalCoroutinesApi::class)
class UniversalSearchViewModel(
    private val storageRepository: StorageRepository,
    private val metadataService: MetadataService,
    private val securityPreferences: SecurityPreferences,
    private val sessionManager: SessionManager,
    private val auditLogService: AuditLogService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val encryptionService: EncryptionService? = null
) : ViewModel() {

    private val _isSearchAuthorized = MutableStateFlow(false)
    val isSearchAuthorized: StateFlow<Boolean> = _isSearchAuthorized.asStateFlow()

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

    private val _searchResults = MutableStateFlow<Map<VaultCategoryType, List<BaseVaultItem>>>(emptyMap())
    val searchResults: StateFlow<Map<VaultCategoryType, List<BaseVaultItem>>> = _searchResults.asStateFlow()

    // Cache of decrypted notes content for the active session to speed up content search
    private val notesContentCache = ConcurrentHashMap<String, String>()
    // Session-scoped caches of decrypted password/email searchable fields (cleared on lock/dispose)
    private val passwordSearchCache = ConcurrentHashMap<String, String>()
    private val emailSearchCache = ConcurrentHashMap<String, String>()
    // Session-scoped cache mapping legacy attachment IDs -> parent email IDs
    private val resolvedAttachmentParentMap = ConcurrentHashMap<String, String>()

    // All active items across all categories (including EMAIL_ATTACHMENT solely for parent-email lookup)
    private val allActiveItems: Flow<List<BaseVaultItem>> = combine(
        metadataService.observeMetadataByCategory(VaultCategoryType.IMAGES),
        metadataService.observeMetadataByCategory(VaultCategoryType.VIDEOS),
        metadataService.observeMetadataByCategory(VaultCategoryType.DOCUMENTS),
        metadataService.observeMetadataByCategory(VaultCategoryType.PASSWORDS),
        metadataService.observeMetadataByCategory(VaultCategoryType.NOTES),
        metadataService.observeMetadataByCategory(VaultCategoryType.EMAILS),
        metadataService.observeMetadataByCategory(VaultCategoryType.EMAIL_ATTACHMENT)
    ) { arrays ->
        arrays.flatMap { it.toList() }
    }

    private val _isBackgrounded = MutableStateFlow(false)
    private val sessionTimerLock = Any()
    private var expirationJob: Job? = null
    @Volatile
    private var activeSearchVaultSessionId: String? = null

    private val authSessionPairFlow: Flow<Boolean> = combine(
        sessionManager.isApplicationSessionActive,
        sessionManager.isVaultSessionActive
    ) { appActive, vaultActive ->
        appActive && vaultActive
    }.distinctUntilChanged()

    private val activeSearchGateFlow: Flow<Boolean> = combine(
        authSessionPairFlow,
        _isBackgrounded
    ) { isSessionPairActive, isBackgrounded ->
        isSessionPairActive && !isBackgrounded
    }.distinctUntilChanged()

    private val authorizedItemsFlow: Flow<List<BaseVaultItem>> =
        activeSearchGateFlow.flatMapLatest { canObserve ->
            if (!canObserve || !isAuthorizedForProtectedSearch()) {
                flowOf(emptyList())
            } else {
                allActiveItems.catch { emit(emptyList()) }
            }
        }

    init {
        viewModelScope.launch {
            activeSearchGateFlow.collect { canSearch ->
                if (canSearch && isAuthorizedForProtectedSearch()) {
                    activeSearchVaultSessionId = sessionManager.getVaultSessionId()
                    _isSearchAuthorized.value = true
                    loadRecentSearches()
                    scheduleVaultExpirationCheck()
                } else {
                    clearSearchSessionState()
                }
            }
        }

        viewModelScope.launch {
            combine(
                authorizedItemsFlow,
                _searchQuery,
                _filters,
                _sortOption,
                _enableContentSearchForNotes
            ) { items, query, filters, sort, contentSearchNotes ->
                val evalVaultSessionId = sessionManager.getVaultSessionId()
                if (
                    _isBackgrounded.value ||
                    !isAuthorizedForProtectedSearch() ||
                    evalVaultSessionId != activeSearchVaultSessionId
                ) {
                    return@combine emptyMap()
                }

                _isLoading.value = true
                try {
                    val primaryItems = items.filter {
                        it.status == VaultItemStatus.ACTIVE &&
                            !VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it)
                    }
                    val emailAttachments = items.filter {
                        it.status == VaultItemStatus.ACTIVE &&
                            VaultLegacyClassifier.isEmailAttachment(it)
                    }

                    val matchingParentEmailIds = if (query.isNotBlank() && emailAttachments.isNotEmpty()) {
                        resolveMatchingParentEmailIds(
                            query = query,
                            attachments = emailAttachments,
                            activeEmails = primaryItems.filter { it.category == VaultCategoryType.EMAILS }
                        )
                    } else {
                        emptySet()
                    }

                    val resultList = mutableListOf<BaseVaultItem>()

                    for (item in primaryItems) {
                        if (_isBackgrounded.value || !isAuthorizedForProtectedSearch()) {
                            return@combine emptyMap()
                        }

                        // 1. Basic Metadata Query Filtering (+ parent email match via attachments)
                        val matchesQuery = if (query.isBlank()) {
                            true
                        } else {
                            val matchesMeta = item.matchesMetadataQuery(query)
                            val matchesAttachment = item.category == VaultCategoryType.EMAILS &&
                                item.id in matchingParentEmailIds

                            if (matchesMeta || matchesAttachment) {
                                true
                            } else if (item.category == VaultCategoryType.PASSWORDS) {
                                getOrDecryptPasswordSearchText(item.id).contains(query, ignoreCase = true)
                            } else if (item.category == VaultCategoryType.EMAILS) {
                                getOrDecryptEmailSearchText(item.id).contains(query, ignoreCase = true)
                            } else if (contentSearchNotes && item.category == VaultCategoryType.NOTES) {
                                // Ephemerally search decrypted notes content
                                val content = getOrDecryptNoteContent(item.id)
                                content.contains(query, ignoreCase = true)
                            } else {
                                false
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
                        val threeDaysAgo = timeMillisProvider() - (3 * 24 * 60 * 60 * 1000L)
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

                    if (
                        _isBackgrounded.value ||
                        !isAuthorizedForProtectedSearch() ||
                        sessionManager.getVaultSessionId() != activeSearchVaultSessionId
                    ) {
                        return@combine emptyMap()
                    }

                    // Log search activity if query is non-empty and authorized (never log raw query text)
                    if (query.isNotBlank()) {
                        val categoryLabel = filters.selectedCategory?.name ?: "ALL"
                        val queryLength = query.length
                        val resultCount = sortedList.size
                        auditLogService?.logEvent(
                            eventType = AuditEventType.SEARCH_PERFORMED,
                            description = "Universal Search performed (screen=UNIVERSAL_SEARCH, category=$categoryLabel, queryLength=$queryLength, resultCount=$resultCount)",
                            severity = AuditLogSeverity.INFO,
                            metadataJson = "{\"screen\":\"UNIVERSAL_SEARCH\",\"category\":\"$categoryLabel\",\"queryLength\":$queryLength,\"resultCount\":$resultCount}"
                        )
                    }

                    sortedList.groupBy { it.category }
                } catch (_: Exception) {
                    emptyMap()
                } finally {
                    _isLoading.value = false
                }
            }.catch {
                clearSearchSessionState()
                emit(emptyMap())
            }.collect { grouped ->
                if (
                    !_isBackgrounded.value &&
                    isAuthorizedForProtectedSearch() &&
                    sessionManager.getVaultSessionId() == activeSearchVaultSessionId
                ) {
                    _searchResults.value = grouped
                } else {
                    clearSearchSessionState()
                }
            }
        }
    }

    fun hasValidApplicationSession(): Boolean {
        return sessionManager.hasValidApplicationSession()
    }

    fun isAuthorizedForProtectedSearch(): Boolean {
        return try {
            sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)
        } catch (_: Exception) {
            runCatching { sessionManager.lockVaultSessionNow() }
            false
        }
    }

    fun checkSessionValidity(): Boolean {
        return ensureAuthorizedOrLock(refreshActivity = false)
    }

    fun onAppBackgrounded() {
        _isBackgrounded.value = true
        clearSearchSessionState()
    }

    fun onAppForegrounded(): Boolean {
        _isBackgrounded.value = false
        val foregroundValid = try {
            sessionManager.validateSessionOnForeground(
                autoLockTimeoutSeconds = securityPreferences.autoLockTimeoutSeconds,
                sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
            )
        } catch (_: Exception) {
            runCatching { sessionManager.lockApplicationSessionNow() }
            false
        }
        if (!foregroundValid) {
            clearSearchSessionState()
            return false
        }
        return checkSessionValidity()
    }

    fun hasActiveExpirationTimer(): Boolean {
        return synchronized(sessionTimerLock) {
            expirationJob?.isActive == true
        }
    }

    fun cancelScheduledExpiration() {
        synchronized(sessionTimerLock) {
            val jobToCancel = expirationJob
            expirationJob = null
            jobToCancel?.cancel()
        }
    }

    private fun scheduleVaultExpirationCheck() {
        val remainingMs = try {
            if (_isBackgrounded.value) {
                cancelScheduledExpiration()
                return
            }
            sessionManager.remainingVaultSessionMillis(securityPreferences.sessionTimeoutSeconds)
        } catch (_: Exception) {
            runCatching { sessionManager.lockVaultSessionNow() }
            clearSearchSessionState()
            return
        }

        if (remainingMs <= 0L) {
            runCatching { sessionManager.lockVaultSessionNow() }
            clearSearchSessionState()
            return
        }

        synchronized(sessionTimerLock) {
            expirationJob?.cancel()
            expirationJob = viewModelScope.launch {
                var pendingDelayMs = remainingMs
                while (pendingDelayMs > 0L) {
                    delay(pendingDelayMs)
                    val nextRemainingMs = try {
                        if (_isBackgrounded.value) return@launch
                        val stillValid = sessionManager.hasValidVaultSession(
                            securityPreferences.sessionTimeoutSeconds
                        )
                        if (!stillValid) {
                            clearSearchSessionState()
                            return@launch
                        }
                        sessionManager.remainingVaultSessionMillis(
                            securityPreferences.sessionTimeoutSeconds
                        )
                    } catch (_: Exception) {
                        runCatching { sessionManager.lockVaultSessionNow() }
                        clearSearchSessionState()
                        return@launch
                    }

                    if (nextRemainingMs <= 0L) {
                        runCatching { sessionManager.lockVaultSessionNow() }
                        clearSearchSessionState()
                        return@launch
                    } else if (nextRemainingMs < pendingDelayMs) {
                        pendingDelayMs = nextRemainingMs
                    } else {
                        return@launch
                    }
                }
            }
        }
    }

    fun onSearchScreenDisposed() {
        clearSearchSessionState()
    }

    fun clearSearchSessionState() {
        cancelScheduledExpiration()
        activeSearchVaultSessionId = null
        _isSearchAuthorized.value = false
        _isLoading.value = false
        _searchResults.value = emptyMap()
        _searchQuery.value = ""
        _filters.value = SearchFilters()
        _enableContentSearchForNotes.value = false
        _recentSearches.value = emptyList()
        notesContentCache.clear()
        passwordSearchCache.clear()
        emailSearchCache.clear()
        resolvedAttachmentParentMap.clear()
    }

    fun authorizeResultNavigation(item: BaseVaultItem): SearchNavigationDecision {
        return try {
            if (!sessionManager.hasValidApplicationSession()) {
                clearSearchSessionState()
                return SearchNavigationDecision.RequiresAppAuth
            }
            if (_isBackgrounded.value || !sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)) {
                clearSearchSessionState()
                return SearchNavigationDecision.RequiresVaultPin
            }
            if (sessionManager.refreshVaultSessionActivity(securityPreferences.sessionTimeoutSeconds)) {
                scheduleVaultExpirationCheck()
            } else {
                clearSearchSessionState()
                return SearchNavigationDecision.RequiresVaultPin
            }
            addRecentSearch(_searchQuery.value)
            SearchNavigationDecision.Authorized(item)
        } catch (_: Exception) {
            runCatching { sessionManager.lockApplicationSessionNow() }
            clearSearchSessionState()
            SearchNavigationDecision.RequiresAppAuth
        }
    }

    private fun ensureAuthorizedOrLock(refreshActivity: Boolean): Boolean {
        if (_isBackgrounded.value) {
            clearSearchSessionState()
            return false
        }
        val authorized = try {
            if (refreshActivity) {
                sessionManager.refreshVaultSessionActivity(securityPreferences.sessionTimeoutSeconds)
            } else {
                sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)
            }
        } catch (_: Exception) {
            runCatching { sessionManager.lockVaultSessionNow() }
            false
        }
        if (!authorized) {
            clearSearchSessionState()
        } else {
            val currentSessionId = sessionManager.getVaultSessionId()
            val sessionChanged = activeSearchVaultSessionId != currentSessionId
            activeSearchVaultSessionId = currentSessionId
            val wasAuthorized = _isSearchAuthorized.value
            _isSearchAuthorized.value = true
            if (!wasAuthorized) {
                loadRecentSearches()
            }
            if (refreshActivity || sessionChanged || !hasActiveExpirationTimer()) {
                scheduleVaultExpirationCheck()
            }
        }
        return authorized
    }

    private suspend fun getOrDecryptNoteContent(noteId: String): String {
        if (!isAuthorizedForProtectedSearch()) {
            notesContentCache.clear()
            return ""
        }
        notesContentCache[noteId]?.let { return it }
        return try {
            val bytesResult = storageRepository.getItemRawBytes(noteId)
            if (bytesResult.isSuccess) {
                val bytes = bytesResult.getOrThrow()
                val jsonStr = String(bytes, Charsets.UTF_8)
                bytes.fill(0) // Secure clear
                if (!isAuthorizedForProtectedSearch()) {
                    notesContentCache.clear()
                    return ""
                }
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

    private suspend fun getOrDecryptPasswordSearchText(itemId: String): String {
        if (!isAuthorizedForProtectedSearch()) {
            passwordSearchCache.clear()
            return ""
        }
        passwordSearchCache[itemId]?.let { return it }
        return try {
            val metaImpl = metadataService as? MetadataServiceImpl ?: return ""
            val rawPayload = metaImpl.getPayload(itemId).getOrNull() as? VaultItemPayload.Password ?: return ""
            val hydrated = if (encryptionService != null && rawPayload.encryptedSensitiveFields.isNotBlank()) {
                SensitiveMetadataCrypto.hydratePasswordPayload(rawPayload, encryptionService)
            } else {
                rawPayload
            }
            if (!isAuthorizedForProtectedSearch()) {
                passwordSearchCache.clear()
                return ""
            }
            val text = listOf(
                hydrated.username,
                hydrated.email,
                hydrated.websiteUrl,
                hydrated.recoveryEmail,
                hydrated.metadata.notes,
                hydrated.categoryName
            ).filter { it.isNotBlank() }.joinToString("\n")
            passwordSearchCache[itemId] = text
            text
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun getOrDecryptEmailSearchText(itemId: String): String {
        if (!isAuthorizedForProtectedSearch()) {
            emailSearchCache.clear()
            return ""
        }
        emailSearchCache[itemId]?.let { return it }
        return try {
            val parts = mutableListOf<String>()
            val bytesResult = storageRepository.getItemRawBytes(itemId)
            if (bytesResult.isSuccess) {
                val bytes = bytesResult.getOrThrow()
                try {
                    val payload = EmailContentPayload.fromJsonString(String(bytes, Charsets.UTF_8))
                    parts.add(payload.emailAddress)
                    parts.add(payload.recoveryEmail)
                    parts.add(payload.provider)
                    parts.add(payload.notes)
                } finally {
                    bytes.fill(0)
                }
            }
            val metaImpl = metadataService as? MetadataServiceImpl
            val metaEmail = metaImpl?.getPayload(itemId)?.getOrNull() as? VaultItemPayload.Email
            if (metaEmail != null) {
                val hydrated = if (encryptionService != null && metaEmail.encryptedSensitiveFields.isNotBlank()) {
                    SensitiveMetadataCrypto.hydrateEmailPayload(metaEmail, encryptionService)
                } else {
                    metaEmail
                }
                parts.add(hydrated.emailAddress)
                parts.add(hydrated.recoveryEmail)
                parts.add(hydrated.provider)
            }
            if (!isAuthorizedForProtectedSearch()) {
                emailSearchCache.clear()
                return ""
            }
            val text = parts.filter { it.isNotBlank() }.joinToString("\n")
            emailSearchCache[itemId] = text
            text
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun resolveMatchingParentEmailIds(
        query: String,
        attachments: List<BaseVaultItem>,
        activeEmails: List<BaseVaultItem>
    ): Set<String> {
        if (_isBackgrounded.value || !isAuthorizedForProtectedSearch()) return emptySet()

        val matchingAttachments = attachments.filter { it.matchesMetadataQuery(query) }
        if (matchingAttachments.isEmpty()) return emptySet()

        val unresolved = matchingAttachments.filter { attach ->
            attach.parentEmailId.isNullOrBlank() && !resolvedAttachmentParentMap.containsKey(attach.id)
        }

        if (unresolved.isNotEmpty() && activeEmails.isNotEmpty()) {
            val unresolvedIds = unresolved.map { it.id }.toSet()
            for (email in activeEmails) {
                if (_isBackgrounded.value || !isAuthorizedForProtectedSearch()) {
                    resolvedAttachmentParentMap.clear()
                    return emptySet()
                }
                try {
                    val bytesResult = storageRepository.getItemRawBytes(email.id)
                    if (bytesResult.isSuccess) {
                        val bytes = bytesResult.getOrThrow()
                        val jsonStr = String(bytes, Charsets.UTF_8)
                        bytes.fill(0)
                        val payload = EmailContentPayload.fromJsonString(jsonStr)
                        for (emailAttachment in payload.attachments) {
                            resolvedAttachmentParentMap[emailAttachment.id] = email.id
                            if (emailAttachment.encryptedFileRef.isNotBlank()) {
                                resolvedAttachmentParentMap[emailAttachment.encryptedFileRef] = email.id
                            }
                            if (emailAttachment.id in unresolvedIds || emailAttachment.encryptedFileRef in unresolvedIds) {
                                val targetId = if (emailAttachment.id in unresolvedIds) emailAttachment.id else emailAttachment.encryptedFileRef
                                metadataService.updateMetadata(targetId) { existing ->
                                    existing.copy(
                                        category = VaultCategoryType.EMAIL_ATTACHMENT,
                                        parentEmailId = email.id
                                    )
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort parent resolution for legacy attachments
                }
            }
        }

        val parentIds = mutableSetOf<String>()
        matchingAttachments.forEach { attach ->
            val parentId = attach.parentEmailId?.takeIf { it.isNotBlank() }
                ?: resolvedAttachmentParentMap[attach.id]
            if (!parentId.isNullOrBlank()) {
                parentIds.add(parentId)
            }
        }
        return parentIds
    }

    fun setSearchQuery(query: String) {
        if (!ensureAuthorizedOrLock(refreshActivity = true)) return
        _searchQuery.value = query
    }

    fun setFilters(filters: SearchFilters) {
        if (!ensureAuthorizedOrLock(refreshActivity = true)) return
        _filters.value = filters
    }

    fun setSortOption(option: GlobalSortOption) {
        if (!ensureAuthorizedOrLock(refreshActivity = true)) return
        _sortOption.value = option
    }

    fun setEnableContentSearchForNotes(enable: Boolean) {
        if (!ensureAuthorizedOrLock(refreshActivity = true)) {
            _enableContentSearchForNotes.value = false
            notesContentCache.clear()
            return
        }
        _enableContentSearchForNotes.value = enable
        if (!enable) {
            notesContentCache.clear()
        }
    }

    // Recent Searches Management
    fun addRecentSearch(query: String) {
        if (query.isBlank()) return
        if (!ensureAuthorizedOrLock(refreshActivity = true)) return
        val current = loadRecentSearchEntries().toMutableList()
        current.removeAll { it.query.equals(query, ignoreCase = true) }
        current.add(0, RecentSearchEntry(query, timeMillisProvider()))
        val updated = current.take(50) // Max 50 entries
        saveRecentSearchEntries(updated)
        _recentSearches.value = updated.map { it.query }
    }

    fun removeRecentSearch(query: String) {
        if (!ensureAuthorizedOrLock(refreshActivity = true)) return
        val current = loadRecentSearchEntries().toMutableList()
        current.removeAll { it.query.equals(query, ignoreCase = true) }
        saveRecentSearchEntries(current)
        _recentSearches.value = current.map { it.query }
    }

    fun clearRecentSearches() {
        if (!ensureAuthorizedOrLock(refreshActivity = false)) return
        _recentSearches.value = emptyList()
        saveRecentSearchEntries(emptyList())
    }

    private data class RecentSearchEntry(val query: String, val timestamp: Long)

    private fun loadRecentSearchEntries(): List<RecentSearchEntry> {
        if (!isAuthorizedForProtectedSearch()) return emptyList()
        val list = mutableListOf<RecentSearchEntry>()
        try {
            val jsonStr = securityPreferences.recentSearchesJson
            val array = JSONArray(jsonStr)
            val now = timeMillisProvider()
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
        if (!isAuthorizedForProtectedSearch()) return
        viewModelScope.launch(ioDispatcher) {
            if (!isAuthorizedForProtectedSearch()) return@launch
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
        viewModelScope.launch(ioDispatcher) {
            if (!isAuthorizedForProtectedSearch()) {
                _recentSearches.value = emptyList()
                return@launch
            }
            val entries = loadRecentSearchEntries()
            val now = timeMillisProvider()
            val thirtyDaysMs = 30L * 24 * 60 * 60 * 1000
            val activeEntries = entries.filter { now - it.timestamp <= thirtyDaysMs }.take(50)
            if (activeEntries.size < entries.size) {
                saveRecentSearchEntries(activeEntries)
            }
            if (isAuthorizedForProtectedSearch()) {
                _recentSearches.value = activeEntries.map { it.query }
            } else {
                _recentSearches.value = emptyList()
            }
        }
    }

    override fun onCleared() {
        clearSearchSessionState()
        super.onCleared()
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val appContext = context.applicationContext
            val vaultDao = VaultDatabase.liveVaultDao(appContext)
            val auditDao = VaultDatabase.liveAuditLogDao(appContext)

            val encryptionService = EncryptionServiceImpl()
            val storageService = StorageServiceImpl(appContext)
            val metadataService = MetadataServiceImpl(vaultDao, encryptionService)
            val integrityService = IntegrityServiceImpl(storageService, metadataService)
            val syncCoordinator = com.example.data.webvault.WebVaultSyncCoordinator.getInstance(appContext)
            val trashService = TrashServiceImpl(
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                syncListener = syncCoordinator.asTrashSyncListener()
            )
            val auditLogService = AuditLogServiceImpl(auditDao)

            val storageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService,
                onItemSaved = { item -> syncCoordinator.enqueueUpload(item.id) }
            )

            val securityPreferences = SecurityPreferences(context.applicationContext)
            val sessionManager = SessionManager.getInstance(context.applicationContext)

            return UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = auditLogService,
                encryptionService = encryptionService
            ) as T
        }
    }
}

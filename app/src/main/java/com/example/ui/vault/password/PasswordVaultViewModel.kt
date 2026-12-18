package com.example.ui.vault.password

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.BaseVaultItem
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
import com.example.data.storage.db.SensitiveMetadataCrypto
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.db.VaultSensitiveDataMigrator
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
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.password.ClipboardSecurityManager
import com.example.data.vault.password.PasswordCollection
import com.example.data.vault.password.PasswordExpiry
import com.example.data.vault.password.PasswordFingerprintUtils
import com.example.data.vault.password.PasswordHealthEvaluator
import com.example.data.vault.password.PasswordHealthReport
import com.example.data.vault.password.PasswordHistoryEntry
import com.example.data.vault.password.PasswordHistoryManager
import com.example.data.vault.password.PasswordStrengthEvaluator
import com.example.data.vault.password.WebsiteUrlValidator
import com.example.security.SessionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.UUID

enum class PasswordTabMode(val label: String) {
    ACTIVE_VAULT("Active Vault"),
    SECURE_TRASH("Recently deleted")
}

enum class PasswordSortOption(val label: String) {
    NEWEST("Newest First"),
    OLDEST("Oldest First"),
    NAME_A_Z("Name A-Z"),
    NAME_Z_A("Name Z-A"),
    FAVORITES_FIRST("Favorites First"),
    RECENTLY_MODIFIED("Recently Modified")
}

enum class PasswordFilterOption(val label: String) {
    ALL("All Passwords"),
    FAVORITES("Favorites"),
    WEAK_PASSWORDS("Weak Passwords"),
    STRONG_PASSWORDS("Strong Passwords"),
    REUSED_PASSWORDS("Reused Passwords"),
    EXPIRED_PASSWORDS("Expired Passwords"),
    RECENTLY_ADDED("Recently Added"),
    RECENTLY_VIEWED("Recently Viewed")
}

sealed interface PasswordVaultUiState {
    object Loading : PasswordVaultUiState
    data class Success(
        val items: List<VaultItemPayload.Password>,
        val totalCount: Int,
        val activeCount: Int,
        val trashCount: Int,
        val healthReport: PasswordHealthReport
    ) : PasswordVaultUiState
    data class Error(val message: String) : PasswordVaultUiState
}

class PasswordVaultViewModel(
    private val vaultDao: VaultDao,
    private val storageRepository: StorageRepository,
    private val encryptionService: EncryptionService,
    private val storageService: StorageService,
    private val metadataService: MetadataServiceImpl,
    private val trashService: TrashService,
    private val auditLogService: AuditLogService,
    private val exportService: ExportService,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val securityPreferences: com.example.data.SecurityPreferences? = null,
    private val webVaultSyncCoordinator: com.example.data.webvault.WebVaultSyncCoordinator? = null,
    private val sessionManager: SessionManager? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow<PasswordVaultUiState>(PasswordVaultUiState.Loading)
    val uiState: StateFlow<PasswordVaultUiState> = _uiState.asStateFlow()

    private val _tabMode = MutableStateFlow(PasswordTabMode.ACTIVE_VAULT)
    val tabMode: StateFlow<PasswordTabMode> = _tabMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedSort = MutableStateFlow(PasswordSortOption.NEWEST)
    val selectedSort: StateFlow<PasswordSortOption> = _selectedSort.asStateFlow()

    private val _selectedFilter = MutableStateFlow(PasswordFilterOption.ALL)
    val selectedFilter: StateFlow<PasswordFilterOption> = _selectedFilter.asStateFlow()

    private val _selectedCategory = MutableStateFlow<String?>(null)
    val selectedCategory: StateFlow<String?> = _selectedCategory.asStateFlow()

    private val _selectedCollection = MutableStateFlow<String?>(null)
    val selectedCollection: StateFlow<String?> = _selectedCollection.asStateFlow()

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    // Active detail item & decrypted password
    private val _selectedDetailItem = MutableStateFlow<VaultItemPayload.Password?>(null)
    val selectedDetailItem: StateFlow<VaultItemPayload.Password?> = _selectedDetailItem.asStateFlow()

    private val _decryptedPassword = MutableStateFlow<String?>(null)
    val decryptedPassword: StateFlow<String?> = _decryptedPassword.asStateFlow()

    private val _isPasswordRevealed = MutableStateFlow(false)
    val isPasswordRevealed: StateFlow<Boolean> = _isPasswordRevealed.asStateFlow()

    // Decrypted History List
    private val _decryptedHistory = MutableStateFlow<List<Pair<PasswordHistoryEntry, String>>>(emptyList())
    val decryptedHistory: StateFlow<List<Pair<PasswordHistoryEntry, String>>> = _decryptedHistory.asStateFlow()

    private val _userNotice = MutableStateFlow<String?>(null)
    val userNotice: StateFlow<String?> = _userNotice.asStateFlow()

    init {
        if (sessionManager != null) {
            combine(
                sessionManager.isApplicationSessionActive,
                sessionManager.isVaultSessionActive
            ) { appActive, vaultActive -> appActive && vaultActive }
                .distinctUntilChanged()
                .onEach { active ->
                    if (!active) {
                        closeDetailModal()
                    }
                }
                .launchIn(viewModelScope)
        }
        loadPasswords()
    }

    fun loadPasswords() {
        viewModelScope.launch(ioDispatcher) {
            _uiState.value = PasswordVaultUiState.Loading
            runCatching {
                trashService.applyRetentionPolicy(
                    com.example.data.storage.model.TrashRetentionPolicy(retentionDays = 30)
                )
            }
            runCatching {
                VaultSensitiveDataMigrator.migrateLegacyPlaintextRowsIfNeeded(
                    vaultDao = vaultDao,
                    encryptionService = metadataService.getEncryptionService(),
                    storageRepository = storageRepository
                )
            }
            runCatching {
                vaultDao.getAllItemsSync()
                    .filter {
                        it.category == VaultCategoryType.PASSWORDS.name &&
                            it.status == VaultItemStatus.ACTIVE.name
                    }
                    .forEach { entity ->
                        if (storageService.getLifecycleState(entity.id) == VaultFileLifecycleState.ENCRYPTED &&
                            storageService.exists(entity.id)
                        ) {
                            storageService.updateLifecycleState(entity.id, VaultFileLifecycleState.AVAILABLE)
                        }
                    }
            }

            val passwordsFlow: Flow<List<VaultItemPayload.Password>> = vaultDao
                .getItemsByCategory(VaultCategoryType.PASSWORDS.name)
                .map { entities ->
                    entities.mapNotNull { entity ->
                        metadataService.toDecryptedPayloadDomain(entity) as? VaultItemPayload.Password
                    }
                }

            combine(
                passwordsFlow,
                _tabMode,
                _searchQuery,
                _selectedSort,
                _selectedFilter,
                _selectedCategory,
                _selectedCollection
            ) { args: Array<Any?> ->
                @Suppress("UNCHECKED_CAST")
                val passwords = args[0] as List<VaultItemPayload.Password>
                val tab = args[1] as PasswordTabMode
                val query = args[2] as String
                val sort = args[3] as PasswordSortOption
                val filter = args[4] as PasswordFilterOption
                val category = args[5] as String?
                val collection = args[6] as String?

                val activeList = passwords.filter { it.metadata.status == VaultItemStatus.ACTIVE }
                val trashList = passwords.filter { it.metadata.status == VaultItemStatus.TRASHED }

                // Calculate full Vault Health Report
                val healthReport = PasswordHealthEvaluator.evaluate(activeList)

                val currentTabList = if (tab == PasswordTabMode.ACTIVE_VAULT) activeList else trashList

                // 1. Category & Collection Filtering
                val categoryFiltered = if (category.isNull_or_blank_safe()) {
                    currentTabList
                } else {
                    currentTabList.filter { it.categoryName.equals(category, ignoreCase = true) }
                }

                val collectionFiltered = if (collection.isNull_or_blank_safe()) {
                    categoryFiltered
                } else {
                    categoryFiltered.filter { p ->
                        PasswordCollection.parseCollectionsJson(p.collectionsJson)
                            .any { c -> c.equals(collection, ignoreCase = true) }
                    }
                }

                // 2. Metadata Search (Website, Username, Email, Category, Collections, Tags, Notes) - No decryption
                val searchedList = if (query.isBlank()) {
                    collectionFiltered
                } else {
                    collectionFiltered.filter { p ->
                        p.metadata.title.contains(query, ignoreCase = true) ||
                        p.username.contains(query, ignoreCase = true) ||
                        p.email.contains(query, ignoreCase = true) ||
                        p.websiteUrl.contains(query, ignoreCase = true) ||
                        p.categoryName.contains(query, ignoreCase = true) ||
                        PasswordCollection.parseCollectionsJson(p.collectionsJson).any { c -> c.contains(query, ignoreCase = true) } ||
                        p.metadata.notes.contains(query, ignoreCase = true) ||
                        p.metadata.tags.any { tag -> tag.name.contains(query, ignoreCase = true) }
                    }
                }

                // 3. Filter Option
                val filteredList = when (filter) {
                    PasswordFilterOption.ALL -> searchedList
                    PasswordFilterOption.FAVORITES -> searchedList.filter { it.metadata.isFavorite }
                    PasswordFilterOption.WEAK_PASSWORDS -> searchedList.filter {
                        it.passwordStrength.equals("Very Weak", ignoreCase = true) ||
                        it.passwordStrength.equals("Weak", ignoreCase = true)
                    }
                    PasswordFilterOption.STRONG_PASSWORDS -> searchedList.filter {
                        it.passwordStrength.equals("Strong", ignoreCase = true) ||
                        it.passwordStrength.equals("Very Strong", ignoreCase = true)
                    }
                    PasswordFilterOption.REUSED_PASSWORDS -> searchedList.filter { p ->
                        p.passwordFingerprint.isNotBlank() &&
                        activeList.count { it.passwordFingerprint == p.passwordFingerprint } > 1
                    }
                    PasswordFilterOption.EXPIRED_PASSWORDS -> searchedList.filter { p ->
                        PasswordExpiry.isExpired(p.metadata.modifiedAt, p.expiryIntervalDays)
                    }
                    PasswordFilterOption.RECENTLY_ADDED -> searchedList.sortedByDescending { it.metadata.createdAt }
                    PasswordFilterOption.RECENTLY_VIEWED -> searchedList.sortedByDescending { it.metadata.lastViewedAt ?: 0L }
                }

                // 4. Sorting
                val sortedList = when (sort) {
                    PasswordSortOption.NEWEST -> filteredList.sortedByDescending { it.metadata.createdAt }
                    PasswordSortOption.OLDEST -> filteredList.sortedBy { it.metadata.createdAt }
                    PasswordSortOption.NAME_A_Z -> filteredList.sortedBy { it.metadata.title.lowercase() }
                    PasswordSortOption.NAME_Z_A -> filteredList.sortedByDescending { it.metadata.title.lowercase() }
                    PasswordSortOption.FAVORITES_FIRST -> filteredList.sortedByDescending { it.metadata.isFavorite }
                    PasswordSortOption.RECENTLY_MODIFIED -> filteredList.sortedByDescending { it.metadata.modifiedAt }
                }

                if (query.isNotBlank()) {
                    auditLogService.logEvent(
                        eventType = AuditEventType.SEARCH_PERFORMED,
                        description = "Password vault search performed (screen=PASSWORD_VAULT, category=${VaultCategoryType.PASSWORDS.name}, tab=${tab.name}, queryLength=${query.length}, resultCount=${sortedList.size})",
                        severity = AuditLogSeverity.INFO,
                        metadataJson = "{\"screen\":\"PASSWORD_VAULT\",\"category\":\"${VaultCategoryType.PASSWORDS.name}\",\"tab\":\"${tab.name}\",\"queryLength\":${query.length},\"resultCount\":${sortedList.size}}"
                    )
                }

                PasswordVaultUiState.Success(
                    items = sortedList,
                    totalCount = currentTabList.size,
                    activeCount = activeList.size,
                    trashCount = trashList.size,
                    healthReport = healthReport
                )
            }.collect { state ->
                _uiState.value = state
            }
        }
    }

    private fun String?.isNull_or_blank_safe(): Boolean = this == null || this.trim().isEmpty()

    fun setTabMode(mode: PasswordTabMode) {
        _tabMode.value = mode
        clearSelection()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(sort: PasswordSortOption) {
        _selectedSort.value = sort
    }

    fun setFilterOption(filter: PasswordFilterOption) {
        _selectedFilter.value = filter
    }

    fun setCategoryFilter(category: String?) {
        _selectedCategory.value = category
    }

    fun setCollectionFilter(collection: String?) {
        _selectedCollection.value = collection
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

    fun selectAll(items: List<VaultItemPayload.Password>) {
        val allIds = items.map { it.metadata.id }.toSet()
        _selectedItemIds.value = allIds
        _isSelectionMode.value = allIds.isNotEmpty()
    }

    fun clearSelection() {
        _selectedItemIds.value = emptySet()
        _isSelectionMode.value = false
    }

    fun clearNotice() {
        _userNotice.value = null
    }

    fun logHealthCheckPerformed() {
        auditLog(AuditEventType.PASSWORD_HEALTH_CHECKED, "Executed local password health evaluation")
    }

    // Detail Modal
    fun openDetailModal(item: VaultItemPayload.Password) {
        _selectedDetailItem.value = item
        clearDecryptedPassword()
        _decryptedHistory.value = emptyList()

        viewModelScope.launch(ioDispatcher) {
            metadataService.updateMetadata(item.metadata.id) {
                it.copy(lastViewedAt = System.currentTimeMillis())
            }
            auditLog(AuditEventType.PASSWORD_VIEWED, "Viewed password metadata for ${item.metadata.title}")

            if (PasswordExpiry.isExpired(item.metadata.modifiedAt, item.expiryIntervalDays)) {
                auditLog(AuditEventType.PASSWORD_EXPIRED, "Detected expired password credential: ${item.metadata.title}")
            }
        }
    }

    fun closeDetailModal() {
        _selectedDetailItem.value = null
        clearDecryptedPassword()
        _decryptedHistory.value = emptyList()
    }

    fun revealPassword() {
        val detailItem = _selectedDetailItem.value ?: return
        viewModelScope.launch(ioDispatcher) {
            val payloadBytesResult = storageService.readEncryptedPayload(detailItem.metadata.id)
            payloadBytesResult.onSuccess { encryptedBytes ->
                val decryptResult = encryptionService.decrypt(encryptedBytes)
                decryptResult.onSuccess { decryptedBytes ->
                    _decryptedPassword.value = String(decryptedBytes, Charsets.UTF_8)
                    _isPasswordRevealed.value = true
                    auditLog(AuditEventType.PASSWORD_REVEALED, "Revealed password for ${detailItem.metadata.title}")
                }.onFailure {
                    _userNotice.value = "Failed to decrypt password payload."
                }
            }.onFailure {
                _userNotice.value = "Encrypted password payload not found."
            }
        }
    }

    fun clearDecryptedPassword() {
        _decryptedPassword.value = null
        _isPasswordRevealed.value = false
    }

    fun copyWithAutoClear(context: Context, label: String, textToCopy: String) {
        val title = _selectedDetailItem.value?.metadata?.title ?: "Credential"
        val prefs = securityPreferences ?: com.example.data.SecurityPreferences(context.applicationContext)
        val timeoutSeconds = prefs.clipboardClearTimeoutSeconds
        val delayMs = com.example.ui.settings.SettingsViewModel.computeClipboardDelayMs(timeoutSeconds)
        ClipboardSecurityManager.copyToClipboardAndScheduleClear(
            context = context,
            label = label,
            sensitiveText = textToCopy,
            clearDelayMs = delayMs,
            scope = viewModelScope,
            onCleared = {
                val secMsg = if (timeoutSeconds > 0) "${timeoutSeconds}s" else "saved"
                auditLog(AuditEventType.CLIPBOARD_AUTO_CLEARED, "Automatically cleared system clipboard after $secMsg timeout")
            }
        )
        auditLog(AuditEventType.PASSWORD_COPIED, "Copied $label for $title to clipboard")
        _userNotice.value = if (timeoutSeconds > 0) {
            "$label copied to clipboard. Auto-clears in ${timeoutSeconds}s."
        } else {
            "$label copied to clipboard."
        }
    }

    fun loadPasswordHistory(item: VaultItemPayload.Password) {
        viewModelScope.launch(ioDispatcher) {
            val historyEntries = PasswordHistoryManager.parseHistoryJson(item.historyJson)
            if (historyEntries.isEmpty()) {
                _decryptedHistory.value = emptyList()
                return@launch
            }

            val decryptedList = mutableListOf<Pair<PasswordHistoryEntry, String>>()
            historyEntries.forEach { entry ->
                try {
                    val bytes = android.util.Base64.decode(entry.encryptedPassword, android.util.Base64.DEFAULT)
                    val decrypted = encryptionService.decrypt(bytes).getOrNull()
                    if (decrypted != null) {
                        decryptedList.add(Pair(entry, String(decrypted, Charsets.UTF_8)))
                    }
                } catch (_: Exception) {}
            }
            _decryptedHistory.value = decryptedList
            auditLog(AuditEventType.PASSWORD_HISTORY_VIEWED, "Unlocked & viewed password history for ${item.metadata.title}")
        }
    }

    // CRUD Handlers
    fun savePassword(
        existingItemId: String?,
        title: String,
        username: String,
        email: String,
        passwordText: String,
        websiteUrl: String,
        recoveryEmail: String,
        notes: String,
        tags: List<String>,
        strengthLabel: String,
        categoryName: String = "Personal",
        collections: List<String> = emptyList(),
        expiryIntervalDays: Long = 0L,
        changeReason: String = "Password Update"
    ) {
        viewModelScope.launch(ioDispatcher) {
            val itemId = existingItemId ?: UUID.randomUUID().toString()
            val now = System.currentTimeMillis()

            val normalizedWebsite = WebsiteUrlValidator.normalize(websiteUrl)
            val fingerprint = PasswordFingerprintUtils.computeFingerprint(passwordText)
            val collectionsJson = PasswordCollection.toCollectionsJson(collections)

            // Calculate history update if modifying existing password
            var updatedHistoryJson = _selectedDetailItem.value?.historyJson ?: "[]"
            if (existingItemId != null) {
                val oldPayloadResult = storageService.readEncryptedPayload(itemId)
                oldPayloadResult.onSuccess { oldEncryptedBytes ->
                    val base64OldEncrypted = android.util.Base64.encodeToString(oldEncryptedBytes, android.util.Base64.DEFAULT)
                    updatedHistoryJson = PasswordHistoryManager.addHistoryEntry(
                        existingHistoryJson = updatedHistoryJson,
                        encryptedOldPassword = base64OldEncrypted,
                        reason = changeReason
                    )
                    auditLog(AuditEventType.PASSWORD_HISTORY_CREATED, "Preserved historical encrypted password for $title")
                }
            }

            // 1. Encrypt plaintext password string
            val strengthEval = PasswordStrengthEvaluator.evaluate(passwordText)
            val passwordBytes = passwordText.toByteArray(Charsets.UTF_8)
            val encryptResult = encryptionService.encrypt(passwordBytes)
            passwordBytes.fill(0)

            encryptResult.onSuccess { encryptedBytes ->
                // 2. Persist encrypted payload in storage engine
                val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)

                writeResult.onSuccess {
                    val lifecycleResult = storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)
                    if (lifecycleResult.isFailure) {
                        _userNotice.value = "Failed to finalize encrypted credential storage."
                        return@onSuccess
                    }

                    // 3. Build BaseVaultItem metadata
                    val baseMetadata = BaseVaultItem(
                        id = itemId,
                        category = VaultCategoryType.PASSWORDS,
                        title = title,
                        displayName = title,
                        createdAt = if (existingItemId != null) {
                            (_selectedDetailItem.value?.metadata?.createdAt ?: now)
                        } else now,
                        modifiedAt = now,
                        status = VaultItemStatus.ACTIVE,
                        securityProfileVersion = 1,
                        notes = notes,
                        tags = tags.map { VaultTag(name = it) },
                        driveFileId = _selectedDetailItem.value?.metadata?.driveFileId
                    )

                    // 4. Build VaultItemPayload.Password
                    val payload = VaultItemPayload.Password(
                        metadata = baseMetadata,
                        websiteUrl = normalizedWebsite,
                        username = username,
                        email = email,
                        encryptedPasswordRef = itemId,
                        recoveryEmail = recoveryEmail,
                        passwordStrength = strengthLabel.ifBlank { strengthEval.level.label },
                        strengthScorePlaceholder = strengthEval.score,
                        passwordFingerprint = fingerprint,
                        categoryName = categoryName,
                        collectionsJson = collectionsJson,
                        expiryIntervalDays = expiryIntervalDays,
                        historyJson = updatedHistoryJson
                    )
                    val preparedPayload = SensitiveMetadataCrypto
                        .preparePasswordPayloadForStorage(payload, metadataService.getEncryptionService())
                        .getOrElse {
                            _userNotice.value = "Failed to encrypt credential metadata."
                            return@onSuccess
                        }

                    // Audit category / collection / reuse events
                    if (_selectedDetailItem.value?.categoryName != categoryName) {
                        auditLog(AuditEventType.PASSWORD_CATEGORY_CHANGED, "Category changed to $categoryName for $title")
                    }
                    if (_selectedDetailItem.value?.collectionsJson != collectionsJson) {
                        auditLog(AuditEventType.PASSWORD_COLLECTION_CHANGED, "Collections updated for $title")
                    }

                    // 5. Save metadata with payload into Room DB (only encryptedFields persisted; no plaintext)
                    metadataService.saveMetadataWithPayload(preparedPayload).onSuccess {
                        webVaultSyncCoordinator?.enqueueUpload(itemId)
                        val eventType = if (existingItemId == null) AuditEventType.PASSWORD_CREATED else AuditEventType.PASSWORD_UPDATED
                        auditLog(eventType, "Saved encrypted password credential: $title")
                        _userNotice.value = if (existingItemId == null) "Credential saved securely." else "Credential updated."
                        _selectedDetailItem.value = payload.copy(
                            encryptedSensitiveFields = preparedPayload.encryptedSensitiveFields
                        )
                    }.onFailure {
                        _userNotice.value = "Failed to save credential metadata."
                    }
                }.onFailure {
                    _userNotice.value = "Failed to write encrypted payload."
                }
            }.onFailure {
                _userNotice.value = "Failed to encrypt password."
            }
        }
    }

    fun toggleFavorite(item: VaultItemPayload.Password) {
        viewModelScope.launch(ioDispatcher) {
            val newFav = !item.metadata.isFavorite
            metadataService.updateMetadata(item.metadata.id) {
                it.copy(isFavorite = newFav)
            }
            auditLog(
                AuditEventType.PASSWORD_FAVORITED,
                "${if (newFav) "Starred" else "Unstarred"} password for ${item.metadata.title}"
            )
        }
    }

    fun moveToTrash(items: List<VaultItemPayload.Password>) {
        if (items.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            var movedCount = 0
            var firstError: Throwable? = null
            items.forEach { item ->
                if (storageService.getLifecycleState(item.metadata.id) == VaultFileLifecycleState.ENCRYPTED &&
                    storageService.exists(item.metadata.id)
                ) {
                    storageService.updateLifecycleState(item.metadata.id, VaultFileLifecycleState.AVAILABLE)
                }
                val result = trashService.moveToTrash(item.metadata.id)
                if (result.isSuccess) {
                    movedCount++
                    auditLog(AuditEventType.PASSWORD_DELETED, "Moved password credential to trash: ${item.metadata.title}")
                } else if (firstError == null) {
                    firstError = result.exceptionOrNull()
                }
            }
            clearSelection()
            if (movedCount > 0) {
                closeDetailModal()
            }
            _userNotice.value = when {
                movedCount == items.size -> "$movedCount credential(s) moved to Recently deleted."
                movedCount > 0 -> "Moved $movedCount of ${items.size} credential(s) to Recently deleted."
                else -> "Failed to move credential(s) to Recently deleted${firstError?.message?.let { ": $it" } ?: "."}"
            }
        }
    }

    fun restoreFromTrash(items: List<VaultItemPayload.Password>) {
        if (items.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            var restoredCount = 0
            var firstError: Throwable? = null
            items.forEach { item ->
                val result = trashService.restoreFromTrash(item.metadata.id)
                if (result.isSuccess) {
                    restoredCount++
                    auditLog(AuditEventType.PASSWORD_RESTORED, "Restored password credential from trash: ${item.metadata.title}")
                } else if (firstError == null) {
                    firstError = result.exceptionOrNull()
                }
            }
            clearSelection()
            _userNotice.value = when {
                restoredCount == items.size -> "$restoredCount credential(s) restored to Vault."
                restoredCount > 0 -> "Restored $restoredCount of ${items.size} credential(s) to Vault."
                else -> "Failed to restore credential(s)${firstError?.message?.let { ": $it" } ?: "."}"
            }
        }
    }

    fun permanentDelete(items: List<VaultItemPayload.Password>) {
        if (items.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            var deletedCount = 0
            var firstError: Throwable? = null
            items.forEach { item ->
                val result = trashService.permanentlyDelete(item.metadata.id)
                if (result.isSuccess) {
                    deletedCount++
                    auditLog(AuditEventType.ITEM_DELETED, "Permanently deleted password credential: ${item.metadata.title}")
                } else if (firstError == null) {
                    firstError = result.exceptionOrNull()
                }
            }
            clearSelection()
            if (deletedCount > 0) {
                closeDetailModal()
            }
            _userNotice.value = when {
                deletedCount == items.size -> "$deletedCount credential(s) permanently purged."
                deletedCount > 0 -> "Permanently purged $deletedCount of ${items.size} credential(s)."
                else -> "Failed to permanently delete credential(s)${firstError?.message?.let { ": $it" } ?: "."}"
            }
        }
    }

    fun exportSelected(items: List<VaultItemPayload.Password>) {
        viewModelScope.launch(ioDispatcher) {
            var exportedCount = 0
            items.forEach { item ->
                val result = exportService.exportItem(
                    item.metadata.id,
                    ExportDestination(ExportDestinationMode.TEMPORARY_CACHE)
                )
                if (result.isSuccess) {
                    exportedCount++
                    auditLog(AuditEventType.PASSWORD_EXPORTED, "Exported encrypted password payload for ${item.metadata.title}")
                }
            }
            clearSelection()
            _userNotice.value = "Exported $exportedCount encrypted credential file(s)."
        }
    }

    override fun onCleared() {
        closeDetailModal()
        super.onCleared()
    }

    private fun auditLog(eventType: AuditEventType, description: String) {
        viewModelScope.launch(ioDispatcher) {
            auditLogService.logEvent(
                eventType = eventType,
                description = description,
                severity = AuditLogSeverity.INFO
            )
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val vaultDao = db.vaultDao()
            val auditDao = db.auditLogDao()

            val appContext = context.applicationContext
            val syncCoordinator = com.example.data.webvault.WebVaultSyncCoordinator.getInstance(appContext)
            val encryptionService: EncryptionService = EncryptionServiceImpl()
            val storageService: StorageService = StorageServiceImpl(appContext)
            val metadataService: MetadataServiceImpl = MetadataServiceImpl(vaultDao, encryptionService)
            val integrityService: IntegrityService = IntegrityServiceImpl(storageService, metadataService)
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

            val securityPreferences = com.example.data.SecurityPreferences(appContext)
            val sessionManager = SessionManager.getInstance(appContext)

            return PasswordVaultViewModel(
                vaultDao = vaultDao,
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = auditLogService,
                exportService = exportService,
                securityPreferences = securityPreferences,
                webVaultSyncCoordinator = syncCoordinator,
                sessionManager = sessionManager
            ) as T
        }
    }
}

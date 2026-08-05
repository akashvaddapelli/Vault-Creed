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
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultEntityMapper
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

enum class PasswordTabMode(val label: String) {
    ACTIVE_VAULT("Active Vault"),
    SECURE_TRASH("Secure Trash")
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
        val weakCount: Int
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
    private val exportService: ExportService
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

    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    // Currently active detail item & temporary decrypted password
    private val _selectedDetailItem = MutableStateFlow<VaultItemPayload.Password?>(null)
    val selectedDetailItem: StateFlow<VaultItemPayload.Password?> = _selectedDetailItem.asStateFlow()

    private val _decryptedPassword = MutableStateFlow<String?>(null)
    val decryptedPassword: StateFlow<String?> = _decryptedPassword.asStateFlow()

    private val _isPasswordRevealed = MutableStateFlow(false)
    val isPasswordRevealed: StateFlow<Boolean> = _isPasswordRevealed.asStateFlow()

    private val _userNotice = MutableStateFlow<String?>(null)
    val userNotice: StateFlow<String?> = _userNotice.asStateFlow()

    init {
        loadPasswords()
    }

    fun loadPasswords() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = PasswordVaultUiState.Loading

            val passwordsFlow: Flow<List<VaultItemPayload.Password>> = vaultDao
                .getItemsByCategory(VaultCategoryType.PASSWORDS.name)
                .map { entities ->
                    entities.mapNotNull { VaultEntityMapper.toPayloadDomain(it) as? VaultItemPayload.Password }
                }

            combine(
                passwordsFlow,
                _tabMode,
                _searchQuery,
                _selectedSort,
                _selectedFilter
            ) { passwords: List<VaultItemPayload.Password>, tab: PasswordTabMode, query: String, sort: PasswordSortOption, filter: PasswordFilterOption ->
                val activeList = passwords.filter { it.metadata.status == VaultItemStatus.ACTIVE }
                val trashList = passwords.filter { it.metadata.status == VaultItemStatus.TRASHED }
                val weakCount = activeList.count {
                    it.passwordStrength.equals("Very Weak", ignoreCase = true) ||
                    it.passwordStrength.equals("Weak", ignoreCase = true)
                }

                val currentTabList = if (tab == PasswordTabMode.ACTIVE_VAULT) activeList else trashList

                // 1. Metadata-only Search Filtering
                val searchedList = if (query.isBlank()) {
                    currentTabList
                } else {
                    currentTabList.filter { p ->
                        p.metadata.title.contains(query, ignoreCase = true) ||
                        p.username.contains(query, ignoreCase = true) ||
                        p.email.contains(query, ignoreCase = true) ||
                        p.websiteUrl.contains(query, ignoreCase = true) ||
                        p.metadata.notes.contains(query, ignoreCase = true) ||
                        p.metadata.tags.any { tag -> tag.name.contains(query, ignoreCase = true) }
                    }
                }

                // 2. Metadata Filter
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
                    PasswordFilterOption.RECENTLY_ADDED -> searchedList.sortedByDescending { it.metadata.createdAt }
                    PasswordFilterOption.RECENTLY_VIEWED -> searchedList.sortedByDescending { it.metadata.lastViewedAt ?: 0L }
                }

                // 3. Metadata Sorting
                val sortedList = when (sort) {
                    PasswordSortOption.NEWEST -> filteredList.sortedByDescending { it.metadata.createdAt }
                    PasswordSortOption.OLDEST -> filteredList.sortedBy { it.metadata.createdAt }
                    PasswordSortOption.NAME_A_Z -> filteredList.sortedBy { it.metadata.title.lowercase() }
                    PasswordSortOption.NAME_Z_A -> filteredList.sortedByDescending { it.metadata.title.lowercase() }
                    PasswordSortOption.FAVORITES_FIRST -> filteredList.sortedByDescending { it.metadata.isFavorite }
                    PasswordSortOption.RECENTLY_MODIFIED -> filteredList.sortedByDescending { it.metadata.modifiedAt }
                }

                PasswordVaultUiState.Success(
                    items = sortedList,
                    totalCount = currentTabList.size,
                    activeCount = activeList.size,
                    trashCount = trashList.size,
                    weakCount = weakCount
                )
            }.collect { state ->
                _uiState.value = state
            }
        }
    }

    fun setTabMode(mode: PasswordTabMode) {
        _tabMode.value = mode
        clearSelection()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        if (query.isNotBlank()) {
            auditLog(AuditEventType.SEARCH_PERFORMED, "Searched password vault metadata: $query")
        }
    }

    fun setSortOption(sort: PasswordSortOption) {
        _selectedSort.value = sort
    }

    fun setFilterOption(filter: PasswordFilterOption) {
        _selectedFilter.value = filter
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

    // Detail Modal Handlers
    fun openDetailModal(item: VaultItemPayload.Password) {
        _selectedDetailItem.value = item
        clearDecryptedPassword()

        // Update lastViewedAt in Room metadata
        viewModelScope.launch(Dispatchers.IO) {
            metadataService.updateMetadata(item.metadata.id) {
                it.copy(lastViewedAt = System.currentTimeMillis())
            }
            auditLog(AuditEventType.PASSWORD_VIEWED, "Viewed password metadata for ${item.metadata.title}")
        }
    }

    fun closeDetailModal() {
        _selectedDetailItem.value = null
        clearDecryptedPassword()
    }

    fun revealPassword() {
        val detailItem = _selectedDetailItem.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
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

    fun logCopyAction(label: String) {
        val title = _selectedDetailItem.value?.metadata?.title ?: "Credential"
        auditLog(AuditEventType.PASSWORD_COPIED, "Copied $label for $title")
        _userNotice.value = "$label copied to clipboard."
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
        strengthLabel: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val itemId = existingItemId ?: UUID.randomUUID().toString()
            val now = System.currentTimeMillis()

            // 1. Encrypt plaintext password string
            val passwordBytes = passwordText.toByteArray(Charsets.UTF_8)
            val encryptResult = encryptionService.encrypt(passwordBytes)

            encryptResult.onSuccess { encryptedBytes ->
                // 2. Persist encrypted payload in storage engine
                val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)

                writeResult.onSuccess {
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
                        tags = tags.map { VaultTag(name = it) }
                    )

                    // 4. Build VaultItemPayload.Password
                    val payload = VaultItemPayload.Password(
                        metadata = baseMetadata,
                        websiteUrl = websiteUrl,
                        username = username,
                        email = email,
                        encryptedPasswordRef = itemId,
                        recoveryEmail = recoveryEmail,
                        passwordStrength = strengthLabel,
                        strengthScorePlaceholder = 100
                    )

                    // 5. Save metadata with payload into Room DB
                    metadataService.saveMetadataWithPayload(payload).onSuccess {
                        val eventType = if (existingItemId == null) AuditEventType.PASSWORD_CREATED else AuditEventType.PASSWORD_UPDATED
                        auditLog(eventType, "Saved encrypted password credential: $title")
                        _userNotice.value = if (existingItemId == null) "Credential saved securely." else "Credential updated."
                        _selectedDetailItem.value = payload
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
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { item ->
                trashService.moveToTrash(item.metadata.id)
                auditLog(AuditEventType.PASSWORD_DELETED, "Moved password credential to trash: ${item.metadata.title}")
            }
            clearSelection()
            closeDetailModal()
            _userNotice.value = "${items.size} credential(s) moved to Secure Trash."
        }
    }

    fun restoreFromTrash(items: List<VaultItemPayload.Password>) {
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { item ->
                trashService.restoreFromTrash(item.metadata.id)
                auditLog(AuditEventType.PASSWORD_RESTORED, "Restored password credential from trash: ${item.metadata.title}")
            }
            clearSelection()
            _userNotice.value = "${items.size} credential(s) restored to Vault."
        }
    }

    fun permanentDelete(items: List<VaultItemPayload.Password>) {
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { item ->
                trashService.permanentlyDelete(item.metadata.id)
                auditLog(AuditEventType.ITEM_DELETED, "Permanently deleted password credential: ${item.metadata.title}")
            }
            clearSelection()
            closeDetailModal()
            _userNotice.value = "${items.size} credential(s) permanently purged."
        }
    }

    fun exportSelected(items: List<VaultItemPayload.Password>) {
        viewModelScope.launch(Dispatchers.IO) {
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

    private fun auditLog(eventType: AuditEventType, description: String) {
        viewModelScope.launch(Dispatchers.IO) {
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

            val encryptionService: EncryptionService = EncryptionServiceImpl()
            val storageService: StorageService = StorageServiceImpl(context.applicationContext)
            val metadataService: MetadataServiceImpl = MetadataServiceImpl(vaultDao)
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

            return PasswordVaultViewModel(
                vaultDao = vaultDao,
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = auditLogService,
                exportService = exportService
            ) as T
        }
    }
}

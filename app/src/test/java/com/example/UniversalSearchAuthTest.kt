package com.example

import android.content.SharedPreferences
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.SessionStorageService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.StorageEvent
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.ProtectedNavigationGuard
import com.example.security.SessionManager
import com.example.security.TotpManager
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.search.SearchFilters
import com.example.ui.search.SearchNavigationDecision
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.vault.VaultPinViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
class UniversalSearchAuthTest {

    private val testDispatcher = StandardTestDispatcher()
    private var currentTimeMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        currentTimeMs = 1_700_000_000_000L
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? MutableSet<String>) ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearRequested) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private fun createAesKey(): SecretKey {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return SecretKeySpec(bytes, "AES")
    }

    private fun createSecurityPreferences(sessionTimeoutSeconds: Int = 300): SecurityPreferences {
        val key = createAesKey()
        val prefs = SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { plain ->
                KeystoreHelper.encryptInternal(
                    plainText = plain,
                    base64Encode = { Base64.getEncoder().encodeToString(it) },
                    secretKeyProvider = { key }
                )
            },
            decryptor = { enc ->
                KeystoreHelper.decryptInternal(
                    encryptedBase64 = enc,
                    base64Decode = { Base64.getDecoder().decode(it) },
                    secretKeyProvider = { key }
                )
            }
        )
        prefs.sessionTimeoutSeconds = sessionTimeoutSeconds
        return prefs
    }

    private class FakeSessionStorageService : SessionStorageService {
        var releaseCount = 0
        override suspend fun storeEphemeralPayload(sessionId: String, itemId: String, decryptedBytes: ByteArray) =
            Result.success(Unit)
        override suspend fun getEphemeralPayload(sessionId: String, itemId: String): ByteArray? = null
        override suspend fun releaseSession(sessionId: String) {
            releaseCount++
        }
        override suspend fun purgeAllEphemeralData() {}
    }

    private class FakeMetadataService(
        initialItems: List<BaseVaultItem> = emptyList(),
        private val throwOnCategory: VaultCategoryType? = null
    ) : MetadataService {
        val itemsFlow = MutableStateFlow(initialItems)
        var observeCount = 0

        override suspend fun getMetadata(itemId: String) =
            Result.success(itemsFlow.value.firstOrNull { it.id == itemId })

        override suspend fun saveMetadata(metadata: BaseVaultItem): Result<Unit> {
            itemsFlow.value = itemsFlow.value + metadata
            return Result.success(Unit)
        }

        override suspend fun updateMetadata(itemId: String, transform: (BaseVaultItem) -> BaseVaultItem) =
            Result.success(Unit)

        override suspend fun deleteMetadata(itemId: String) = Result.success(Unit)

        override suspend fun getAllMetadata(): Result<List<BaseVaultItem>> = Result.success(itemsFlow.value)

        override fun observeMetadataByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>> {
            if (throwOnCategory == category) {
                return flow { throw IllegalStateException("Simulated metadata read failure") }
            }
            return itemsFlow.map { list ->
                observeCount++
                list.filter { it.category == category }
            }
        }

        override suspend fun searchMetadata(query: String) = emptyList<BaseVaultItem>()
    }

    private class FakeStorageRepository(
        private val rawNotePayloads: Map<String, ByteArray> = emptyMap(),
        private val throwOnRead: Boolean = false
    ) : StorageRepository {
        var rawReadCount = 0

        override suspend fun saveItem(payload: VaultItemPayload, rawBytes: ByteArray): Result<BaseVaultItem> =
            Result.failure(UnsupportedOperationException())

        override suspend fun getItemPayload(itemId: String): Result<VaultItemPayload> =
            Result.failure(UnsupportedOperationException())

        override suspend fun getItemRawBytes(itemId: String): Result<ByteArray> {
            rawReadCount++
            if (throwOnRead) {
                throw SecurityException("Simulated decryption failure")
            }
            val bytes = rawNotePayloads[itemId]
            return if (bytes != null) {
                Result.success(bytes.copyOf())
            } else {
                Result.failure(NoSuchElementException(itemId))
            }
        }

        override suspend fun deleteItem(itemId: String): Result<Unit> = Result.success(Unit)
        override fun observeItemsByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>> = emptyFlow()
        override fun observeStorageEvents(): Flow<StorageEvent> = emptyFlow()
    }

    private class FakeAuditLogService : AuditLogService {
        val events = mutableListOf<Pair<AuditEventType, String>>()

        override suspend fun logEvent(
            eventType: AuditEventType,
            description: String,
            severity: AuditLogSeverity,
            actorId: String,
            metadataJson: String?
        ): Result<Unit> {
            events.add(eventType to description)
            return Result.success(Unit)
        }

        override fun observeLogs(limit: Int): Flow<List<AuditLog>> = emptyFlow()
        override suspend fun purgeLogsOlderThan(days: Int): Result<Int> = Result.success(0)
    }

    private fun sampleItems(): List<BaseVaultItem> = listOf(
        BaseVaultItem(
            id = "pw-1",
            title = "Bank Master Password",
            category = VaultCategoryType.PASSWORDS,
            isFavorite = true,
            lastOpenedAt = currentTimeMs - 1_000L
        ),
        BaseVaultItem(
            id = "note-1",
            title = "Private Seed Note",
            category = VaultCategoryType.NOTES,
            isFavorite = false,
            lastOpenedAt = null
        ),
        BaseVaultItem(
            id = "doc-1",
            title = "Passport Scan",
            category = VaultCategoryType.DOCUMENTS,
            isFavorite = true,
            lastOpenedAt = currentTimeMs - 2_000L
        )
    )

    private fun createSessionManager(shouldThrowTime: () -> Boolean = { false }): SessionManager {
        return SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = {
                if (shouldThrowTime()) throw IllegalStateException("Clock fault")
                currentTimeMs
            }
        )
    }

    private fun createViewModel(
        sessionManager: SessionManager,
        securityPreferences: SecurityPreferences = createSecurityPreferences(),
        metadataService: MetadataService = FakeMetadataService(sampleItems()),
        storageRepository: StorageRepository = FakeStorageRepository(),
        auditLogService: AuditLogService? = FakeAuditLogService()
    ): UniversalSearchViewModel {
        return UniversalSearchViewModel(
            storageRepository = storageRepository,
            metadataService = metadataService,
            securityPreferences = securityPreferences,
            sessionManager = sessionManager,
            auditLogService = auditLogService,
            ioDispatcher = testDispatcher,
            timeMillisProvider = { currentTimeMs }
        )
    }

    @Test
    fun `search while completely locked returns no results and blocks query mutation`() = runTest {
        val sessionManager = createSessionManager()
        val metadataService = FakeMetadataService(sampleItems())
        val auditService = FakeAuditLogService()
        val vm = createViewModel(
            sessionManager = sessionManager,
            metadataService = metadataService,
            auditLogService = auditService
        )

        advanceUntilIdle()
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())

        vm.setSearchQuery("Bank")
        vm.setFilters(SearchFilters(isFavoriteOnly = true))
        vm.setEnableContentSearchForNotes(true)
        advanceUntilIdle()

        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertFalse(vm.enableContentSearchForNotes.value)
        assertTrue(auditService.events.isEmpty())
        assertTrue(vm.authorizeResultNavigation(sampleItems().first()) is SearchNavigationDecision.RequiresAppAuth)
    }

    @Test
    fun `search while app session active but vault locked returns no results and requires vault pin`() = runTest {
        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        val vm = createViewModel(sessionManager = sessionManager)

        advanceUntilIdle()
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())

        vm.setSearchQuery("Passport")
        advanceUntilIdle()
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals(SearchNavigationDecision.RequiresVaultPin, vm.authorizeResultNavigation(sampleItems()[2]))
    }

    @Test
    fun `search while unlocked returns filtered metadata results and authorizes result navigation`() = runTest {
        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val auditService = FakeAuditLogService()
        val vm = createViewModel(
            sessionManager = sessionManager,
            auditLogService = auditService
        )

        advanceUntilIdle()
        assertTrue(vm.isSearchAuthorized.value)
        assertEquals(3, vm.searchResults.value.values.flatten().size)

        vm.setFilters(SearchFilters(isFavoriteOnly = true))
        vm.setSearchQuery("Bank")
        advanceUntilIdle()

        val passwordResults = vm.searchResults.value[VaultCategoryType.PASSWORDS].orEmpty()
        assertEquals(1, passwordResults.size)
        assertEquals("pw-1", passwordResults.first().id)

        val decision = vm.authorizeResultNavigation(passwordResults.first())
        assertTrue(decision is SearchNavigationDecision.Authorized)
        assertEquals("pw-1", (decision as SearchNavigationDecision.Authorized).item.id)
        assertTrue(auditService.events.any { it.first == AuditEventType.SEARCH_PERFORMED })
    }

    @Test
    fun `session expiration during search clears results query filters and blocks further retrieval`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 60)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setSearchQuery("Passport")
        advanceUntilIdle()
        assertEquals(1, vm.searchResults.value[VaultCategoryType.DOCUMENTS]?.size)

        // Advance time beyond sessionTimeoutSeconds (60s)
        currentTimeMs += 61_000L

        // Trigger another search action after expiration
        vm.setSearchQuery("Bank")
        advanceUntilIdle()

        assertFalse(vm.isSearchAuthorized.value)
        assertFalse(sessionManager.isVaultSessionActive.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
    }

    @Test
    fun `session expiration before opening a result rejects navigation and clears search state`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 60)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setSearchQuery("Bank")
        advanceUntilIdle()

        val selectedItem = vm.searchResults.value[VaultCategoryType.PASSWORDS]!!.first()

        // Expire session right before tapping the search result
        currentTimeMs += 60_000L

        val decision = vm.authorizeResultNavigation(selectedItem)
        assertEquals(SearchNavigationDecision.RequiresVaultPin, decision)
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
    }

    @Test
    fun `locking session invalidates and clears search results query filters and notes search flag`() = runTest {
        val sessionManager = createSessionManager()
        val storageRepo = FakeStorageRepository(
            rawNotePayloads = mapOf("note-1" to """{"plainTextContent":"alpha recovery secret","markdownContent":""}""".toByteArray())
        )
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(
            sessionManager = sessionManager,
            storageRepository = storageRepo
        )

        advanceUntilIdle()
        vm.setEnableContentSearchForNotes(true)
        vm.setFilters(SearchFilters(selectedCategory = VaultCategoryType.NOTES))
        vm.setSearchQuery("Private")
        advanceUntilIdle()

        assertEquals(1, vm.searchResults.value[VaultCategoryType.NOTES]?.size)
        assertTrue(vm.isSearchAuthorized.value)

        // Lock vault session
        sessionManager.invalidateVaultSession()
        advanceUntilIdle()

        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertFalse(vm.enableContentSearchForNotes.value)
        assertTrue(vm.recentSearches.value.isEmpty())
    }

    @Test
    fun `direct navigation to protected destinations while locked redirects fail closed`() {
        val sessionManager = createSessionManager()

        // Fully locked -> always DIAGNOSTIC
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 300)
        )
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 300)
        )

        // Application session active only -> protected destinations require VAULT_PIN
        sessionManager.startApplicationSession()
        assertEquals(
            AppScreen.DASHBOARD,
            ProtectedNavigationGuard.resolveScreen(AppScreen.DASHBOARD, sessionManager, 300)
        )
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 300)
        )
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 300)
        )

        // Vault session unlocked -> protected destinations permitted
        sessionManager.startVaultSession()
        assertEquals(
            AppScreen.SEARCH,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 300)
        )
        assertEquals(
            AppScreen.VAULT_CATEGORY,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )

        // Expired vault session -> reverts to VAULT_PIN
        currentTimeMs += 301_000L
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )
    }

    @Test
    fun `authentication failures keep SessionManager locked and unexpected exceptions fail closed`() = runTest {
        var clockShouldThrow = false
        val sessionManager = createSessionManager { clockShouldThrow }
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 300)
        val totpSecret = "JBSWY3DPEHPK3PXP"
        prefs.totpSecret = totpSecret
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin("123456", salt)

        // Failed TOTP must not start application session
        val diagnosticVm = DiagnosticViewModel(
            securityPreferences = prefs,
            timeSecondsProvider = { currentTimeMs / 1000L },
            sessionManager = sessionManager
        )
        val validTotp = TotpManager.generateTotpCode(totpSecret, currentTimeMs / 1000L)
        val wrongTotp = if (validTotp == "000000") "999999" else "000000"
        diagnosticVm.verifyDiagnosticCode(wrongTotp, onSuccess = {}, onFailure = {})
        assertFalse(sessionManager.hasValidApplicationSession())

        // Valid TOTP starts application session, but failed Vault PIN keeps vault locked
        diagnosticVm.verifyDiagnosticCode(validTotp, onSuccess = {}, onFailure = {})
        assertTrue(sessionManager.hasValidApplicationSession())
        assertFalse(sessionManager.hasValidVaultSession(300))

        val pinVm = VaultPinViewModel(prefs, sessionManager)
        pinVm.onPinNumberClick("9")
        pinVm.onPinNumberClick("9")
        pinVm.onPinNumberClick("9")
        pinVm.onPinNumberClick("9")
        pinVm.onPinNumberClick("9")
        pinVm.onPinNumberClick("9")
        var unlockCalled = false
        pinVm.unlockVault { unlockCalled = true }
        assertFalse(unlockCalled)
        assertFalse(sessionManager.hasValidVaultSession(300))

        // Valid PIN unlocks vault
        "123456".forEach { pinVm.onPinNumberClick(it.toString()) }
        pinVm.unlockVault { unlockCalled = true }
        assertTrue(unlockCalled)
        assertTrue(sessionManager.hasValidVaultSession(300))

        // Unexpected clock exception during search/navigation validation must fail closed
        val failingMetadataService = FakeMetadataService(
            initialItems = sampleItems(),
            throwOnCategory = VaultCategoryType.DOCUMENTS
        )
        val vm = createViewModel(
            sessionManager = sessionManager,
            securityPreferences = prefs,
            metadataService = failingMetadataService,
            storageRepository = FakeStorageRepository(throwOnRead = true)
        )
        advanceUntilIdle()

        clockShouldThrow = true
        assertFalse(vm.isAuthorizedForProtectedSearch())
        assertFalse(sessionManager.isVaultSessionActive.value)
        assertEquals(SearchNavigationDecision.RequiresVaultPin, vm.authorizeResultNavigation(sampleItems().first()))
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )
        // Re-unlock briefly and verify foreground validation exception also locks application session fail closed
        clockShouldThrow = false
        sessionManager.startVaultSession()
        sessionManager.recordAppBackgrounded()
        clockShouldThrow = true
        assertFalse(sessionManager.validateSessionOnForeground(60, 300))
        assertFalse(sessionManager.hasValidApplicationSession())
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300)
        )
        assertTrue(vm.searchResults.value.isEmpty())
    }

    @Test
    fun `session expires while search screen remains visible and validation clears previously displayed results`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 60)
        val storageRepo = FakeStorageRepository(
            rawNotePayloads = mapOf("note-1" to """{"plainTextContent":"alpha secret body","markdownContent":""}""".toByteArray())
        )
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(
            sessionManager = sessionManager,
            securityPreferences = prefs,
            storageRepository = storageRepo
        )

        advanceUntilIdle()
        vm.setEnableContentSearchForNotes(true)
        vm.setSearchQuery("Private")
        advanceUntilIdle()

        val previouslyDisplayed = vm.searchResults.value[VaultCategoryType.NOTES].orEmpty()
        assertEquals(1, previouslyDisplayed.size)
        assertTrue(vm.isSearchAuthorized.value)

        // Advance time beyond sessionTimeoutSeconds with no query/filter interaction while search screen stays visible
        currentTimeMs += 61_000L

        // Recomposition / lifecycle validation triggers checkSessionValidity()
        assertFalse(vm.checkSessionValidity())
        advanceUntilIdle()

        assertFalse(vm.isSearchAuthorized.value)
        assertFalse(sessionManager.isVaultSessionActive.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertFalse(vm.enableContentSearchForNotes.value)
        assertTrue(vm.recentSearches.value.isEmpty())
        assertEquals(
            SearchNavigationDecision.RequiresVaultPin,
            vm.authorizeResultNavigation(previouslyDisplayed.first())
        )
    }

    @Test
    fun `backgrounding clears search metadata and session expiration in background locks on foreground return`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 60)
        prefs.autoLockTimeoutSeconds = 120
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setFilters(SearchFilters(isFavoriteOnly = true))
        vm.setSearchQuery("Bank")
        advanceUntilIdle()

        val previouslyDisplayed = vm.searchResults.value[VaultCategoryType.PASSWORDS].orEmpty()
        assertEquals(1, previouslyDisplayed.size)

        // App enters background (ON_STOP)
        sessionManager.recordAppBackgrounded()
        vm.onAppBackgrounded()
        advanceUntilIdle()

        // Search screen must not retain sensitive metadata while backgrounded
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertTrue(vm.recentSearches.value.isEmpty())

        // Vault session expires while application is backgrounded (70s >= 60s vault timeout, < 120s auto-lock)
        currentTimeMs += 70_000L

        // Returning to foreground rejects access and locks vault session
        assertFalse(vm.onAppForegrounded())
        advanceUntilIdle()

        assertTrue(sessionManager.hasValidApplicationSession())
        assertFalse(sessionManager.hasValidVaultSession(prefs.sessionTimeoutSeconds))
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals(
            SearchNavigationDecision.RequiresVaultPin,
            vm.authorizeResultNavigation(previouslyDisplayed.first())
        )
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, prefs.sessionTimeoutSeconds)
        )
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, prefs.sessionTimeoutSeconds)
        )
    }

    @Test
    fun `application returning to foreground after background auto-lock expiration locks app and rejects protected navigation`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 300)
        prefs.autoLockTimeoutSeconds = 60
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setSearchQuery("Passport")
        advanceUntilIdle()
        val previousItem = vm.searchResults.value[VaultCategoryType.DOCUMENTS]!!.first()

        // Background the app, then exceed autoLockTimeoutSeconds (60s)
        sessionManager.recordAppBackgrounded()
        vm.onAppBackgrounded()
        currentTimeMs += 65_000L

        // Returning to foreground must lock BOTH application and vault sessions
        assertFalse(vm.onAppForegrounded())
        advanceUntilIdle()

        assertFalse(sessionManager.hasValidApplicationSession())
        assertFalse(sessionManager.hasValidVaultSession(prefs.sessionTimeoutSeconds))
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals(SearchNavigationDecision.RequiresAppAuth, vm.authorizeResultNavigation(previousItem))
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, prefs.sessionTimeoutSeconds)
        )
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, prefs.sessionTimeoutSeconds)
        )
        assertEquals(
            AppScreen.DIAGNOSTIC,
            ProtectedNavigationGuard.resolveScreen(AppScreen.DASHBOARD, sessionManager, prefs.sessionTimeoutSeconds)
        )
    }

    @Test
    fun `application returning to foreground before expiration preserves session while keeping cleared background results empty`() = runTest {
        val sessionManager = createSessionManager()
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 300)
        prefs.autoLockTimeoutSeconds = 60
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setSearchQuery("Bank")
        advanceUntilIdle()
        assertEquals(1, vm.searchResults.value[VaultCategoryType.PASSWORDS]?.size)

        // Background clears transient search data immediately
        sessionManager.recordAppBackgrounded()
        vm.onAppBackgrounded()
        advanceUntilIdle()
        assertTrue(vm.searchResults.value.isEmpty())
        assertFalse(vm.isSearchAuthorized.value)

        // Return after 20s (< 60s auto-lock, < 300s vault timeout)
        currentTimeMs += 20_000L
        assertTrue(vm.onAppForegrounded())
        advanceUntilIdle()

        assertTrue(vm.isSearchAuthorized.value)
        assertEquals("", vm.searchQuery.value)
        assertEquals(
            AppScreen.SEARCH,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, prefs.sessionTimeoutSeconds)
        )
    }

    @Test
    fun `direct navigation to all protected destinations after expiration is rejected`() {
        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        assertEquals(AppScreen.SEARCH, ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 45))
        assertEquals(AppScreen.VAULT_HOME, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 45))
        assertEquals(AppScreen.VAULT_CATEGORY, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 45))

        // Expire exactly at boundary (45s)
        currentTimeMs += 45_000L

        assertEquals(AppScreen.VAULT_PIN, ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 45))
        assertEquals(AppScreen.VAULT_PIN, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 45))
        assertEquals(AppScreen.VAULT_PIN, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 45))
        assertFalse(sessionManager.isVaultSessionActive.value)
    }

    @Test
    fun `session validation exception in preferences or clock fails closed and clears search state`() = runTest {
        var throwPrefsFault = false
        val sessionManager = createSessionManager { throwPrefsFault }
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 120)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        val vm = createViewModel(sessionManager = sessionManager, securityPreferences = prefs)

        advanceUntilIdle()
        vm.setSearchQuery("Private")
        advanceUntilIdle()
        assertEquals(1, vm.searchResults.value[VaultCategoryType.NOTES]?.size)

        // Inject fault during session validation
        throwPrefsFault = true

        assertFalse(vm.checkSessionValidity())
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertFalse(sessionManager.isVaultSessionActive.value)
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 120)
        )
    }

    @Test
    fun `foreground idle timeout expires automatically without user interaction and clears visible results`() = runTest(testDispatcher) {
        val baseTimeMs = 1_700_000_000_000L
        val dynamicClock = { baseTimeMs + testScheduler.currentTime }
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = dynamicClock
        )
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 30)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val vm = UniversalSearchViewModel(
            storageRepository = FakeStorageRepository(),
            metadataService = FakeMetadataService(sampleItems()),
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = FakeAuditLogService(),
            ioDispatcher = testDispatcher,
            timeMillisProvider = dynamicClock
        )

        runCurrent()
        vm.setFilters(SearchFilters(isFavoriteOnly = true))
        vm.setSearchQuery("Bank")
        runCurrent()

        assertTrue(vm.isSearchAuthorized.value)
        assertTrue(vm.hasActiveExpirationTimer())
        assertEquals(1, vm.searchResults.value[VaultCategoryType.PASSWORDS]?.size)

        // Advance just before timeout (29s < 30s) with zero user interaction
        advanceTimeBy(29_000L)
        runCurrent()
        assertTrue(vm.isSearchAuthorized.value)
        assertTrue(vm.hasActiveExpirationTimer())
        assertEquals(1, vm.searchResults.value[VaultCategoryType.PASSWORDS]?.size)

        // Cross 30s idle timeout boundary with no user interaction or manual checkSessionValidity()
        advanceTimeBy(1_000L)
        runCurrent()

        assertFalse(sessionManager.isVaultSessionActive.value)
        assertFalse(sessionManager.hasValidVaultSession(30))
        assertFalse(vm.isSearchAuthorized.value)
        assertFalse(vm.hasActiveExpirationTimer())
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertFalse(vm.enableContentSearchForNotes.value)
        assertTrue(vm.recentSearches.value.isEmpty())
        assertEquals(
            AppScreen.VAULT_PIN,
            ProtectedNavigationGuard.resolveScreen(AppScreen.SEARCH, sessionManager, 30)
        )
    }

    @Test
    fun `user search activity cancels prior expiration timer and reschedules from latest interaction`() = runTest(testDispatcher) {
        val baseTimeMs = 1_700_000_000_000L
        val dynamicClock = { baseTimeMs + testScheduler.currentTime }
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = dynamicClock
        )
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 30)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val vm = UniversalSearchViewModel(
            storageRepository = FakeStorageRepository(),
            metadataService = FakeMetadataService(sampleItems()),
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = FakeAuditLogService(),
            ioDispatcher = testDispatcher,
            timeMillisProvider = dynamicClock
        )

        runCurrent()
        vm.setSearchQuery("Bank")
        runCurrent()
        assertTrue(vm.hasActiveExpirationTimer())

        // Wait 20s, then interact to refresh session idle window to t=20s..50s
        advanceTimeBy(20_000L)
        runCurrent()
        vm.setSearchQuery("Passport")
        runCurrent()
        assertEquals(1, vm.searchResults.value[VaultCategoryType.DOCUMENTS]?.size)

        // Advance to t=35s (past initial 30s deadline, before refreshed 50s deadline)
        advanceTimeBy(15_000L)
        runCurrent()
        assertTrue(vm.isSearchAuthorized.value)
        assertTrue(vm.hasActiveExpirationTimer())
        assertEquals(1, vm.searchResults.value[VaultCategoryType.DOCUMENTS]?.size)

        // Advance to t=50s (refreshed deadline reached)
        advanceTimeBy(15_000L)
        runCurrent()
        assertFalse(vm.isSearchAuthorized.value)
        assertFalse(sessionManager.isVaultSessionActive.value)
        assertFalse(vm.hasActiveExpirationTimer())
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
    }

    @Test
    fun `reauthentication after idle expiration cancels stale state and never restores previous query or filters`() = runTest(testDispatcher) {
        val baseTimeMs = 1_700_000_000_000L
        val dynamicClock = { baseTimeMs + testScheduler.currentTime }
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = dynamicClock
        )
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 30)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val vm = UniversalSearchViewModel(
            storageRepository = FakeStorageRepository(),
            metadataService = FakeMetadataService(sampleItems()),
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = FakeAuditLogService(),
            ioDispatcher = testDispatcher,
            timeMillisProvider = dynamicClock
        )

        runCurrent()
        vm.setFilters(SearchFilters(isFavoriteOnly = true))
        vm.setEnableContentSearchForNotes(true)
        vm.setSearchQuery("Bank")
        runCurrent()
        assertEquals(1, vm.searchResults.value[VaultCategoryType.PASSWORDS]?.size)

        // Expire in foreground automatically
        advanceTimeBy(30_000L)
        runCurrent()
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())

        // Reauthenticate with a fresh Vault PIN session
        sessionManager.startVaultSession()
        runCurrent()

        assertTrue(vm.isSearchAuthorized.value)
        assertTrue(vm.hasActiveExpirationTimer())
        assertEquals("", vm.searchQuery.value)
        assertEquals(SearchFilters(), vm.filters.value)
        assertFalse(vm.enableContentSearchForNotes.value)
        assertEquals(3, vm.searchResults.value.values.flatten().size)
    }

    @Test
    fun `screen disposal cancels scheduled expiration timer cleanly`() = runTest(testDispatcher) {
        val baseTimeMs = 1_700_000_000_000L
        val dynamicClock = { baseTimeMs + testScheduler.currentTime }
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = dynamicClock
        )
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 30)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val vm = UniversalSearchViewModel(
            storageRepository = FakeStorageRepository(),
            metadataService = FakeMetadataService(sampleItems()),
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = FakeAuditLogService(),
            ioDispatcher = testDispatcher,
            timeMillisProvider = dynamicClock
        )

        runCurrent()
        vm.setSearchQuery("Private")
        runCurrent()
        assertTrue(vm.hasActiveExpirationTimer())

        vm.onSearchScreenDisposed()
        assertFalse(vm.hasActiveExpirationTimer())
        assertFalse(vm.isSearchAuthorized.value)
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)

        // Advancing past old timeout does not crash or resurrect search state
        advanceTimeBy(40_000L)
        runCurrent()
        assertFalse(vm.hasActiveExpirationTimer())
        assertTrue(vm.searchResults.value.isEmpty())
    }

    @Test
    fun `scheduled idle timer exception fails closed and clears search state`() = runTest(testDispatcher) {
        val baseTimeMs = 1_700_000_000_000L
        var throwClockFault = false
        val dynamicClock = {
            if (throwClockFault) throw IllegalStateException("Clock fault")
            baseTimeMs + testScheduler.currentTime
        }
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = dynamicClock
        )
        val prefs = createSecurityPreferences(sessionTimeoutSeconds = 30)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val vm = UniversalSearchViewModel(
            storageRepository = FakeStorageRepository(),
            metadataService = FakeMetadataService(sampleItems()),
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = FakeAuditLogService(),
            ioDispatcher = testDispatcher,
            timeMillisProvider = dynamicClock
        )

        runCurrent()
        vm.setSearchQuery("Private")
        runCurrent()
        assertTrue(vm.hasActiveExpirationTimer())
        assertEquals(1, vm.searchResults.value[VaultCategoryType.NOTES]?.size)

        // Inject clock fault before the scheduled timer wakes up
        throwClockFault = true
        advanceTimeBy(30_000L)
        runCurrent()

        assertFalse(sessionManager.isVaultSessionActive.value)
        assertFalse(vm.isSearchAuthorized.value)
        assertFalse(vm.hasActiveExpirationTimer())
        assertTrue(vm.searchResults.value.isEmpty())
        assertEquals("", vm.searchQuery.value)
    }

    @Test
    fun `clock rollback simulation does not extend session`() = runTest(testDispatcher) {
        var clockTime = 1_000_000L
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = { clockTime }
        )
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        assertTrue(sessionManager.hasValidVaultSession(30))

        // Advance clock by 35s (> 30s timeout)
        clockTime += 35_000L
        assertFalse(sessionManager.hasValidVaultSession(30))

        // Attempting a clock rollback (moving clock backward) must NOT restore the expired session
        clockTime = 1_005_000L
        assertFalse(sessionManager.hasValidVaultSession(30))
    }

    @Test
    fun `clock forward manipulation causes immediate expiration`() = runTest(testDispatcher) {
        var clockTime = 1_000_000L
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = { clockTime }
        )
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        assertTrue(sessionManager.hasValidVaultSession(30))

        // Artificially jump clock forward by 1 hour
        clockTime += 3_600_000L
        assertFalse(sessionManager.hasValidVaultSession(30))
    }

    @Test
    fun `clock provider exception fails closed and locks session`() = runTest(testDispatcher) {
        var throwClock = false
        val sessionManager = SessionManager(
            sessionStorageService = FakeSessionStorageService(),
            timeMillisProvider = {
                if (throwClock) throw UnsupportedOperationException("Broken clock")
                1000L
            }
        )
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        assertTrue(sessionManager.hasValidVaultSession(30))

        // Break clock provider and verify time-dependent check catches exception and fails closed
        throwClock = true
        assertFalse(sessionManager.hasValidVaultSession(30))
        assertFalse(sessionManager.isVaultSessionActive.value)
    }
}

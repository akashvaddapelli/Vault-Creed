package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.DocumentType
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.AuditLogEntity
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.security.KeystoreHelper
import com.example.security.SessionManager
import com.example.ui.search.SearchFilters
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.vault.image.ImageGalleryState
import com.example.ui.vault.image.ImageGalleryViewModel
import com.example.ui.vault.password.PasswordVaultUiState
import com.example.ui.vault.password.PasswordVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SearchAuditPrivacyTest {

    companion object {
        private const val SECRET_QUERY = "SECRETQUERY123"
    }

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var storageService: StorageServiceImpl
    private lateinit var encryptionService: TestAesEncryptionService
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var realAuditLogService: AuditLogServiceImpl
    private lateinit var recordingAuditLogService: RecordingAuditLogService
    private lateinit var exportService: ExportServiceImpl
    private lateinit var thumbnailService: ThumbnailServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var imageImportService: ImageImportServiceImpl
    private lateinit var sessionManager: SessionManager
    private lateinit var securityPreferences: SecurityPreferences

    private val testDispatcher = UnconfinedTestDispatcher()
    private val storesToClear = mutableListOf<ViewModelStore>()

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

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearRequested = true }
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

    private class TestAesEncryptionService : EncryptionService {
        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> = Result.success(plaintext.copyOf())
        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> = Result.success(ciphertext.copyOf())
        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private class RecordingAuditLogService(
        private val delegate: AuditLogService
    ) : AuditLogService {
        val recordedLogs: MutableList<AuditLog> = Collections.synchronizedList(mutableListOf())

        override suspend fun logEvent(
            eventType: AuditEventType,
            description: String,
            severity: AuditLogSeverity,
            actorId: String,
            metadataJson: String?
        ): Result<Unit> {
            recordedLogs.add(
                AuditLog(
                    id = UUID.randomUUID().toString(),
                    timestamp = System.currentTimeMillis(),
                    eventType = eventType,
                    description = description,
                    actorId = actorId,
                    severity = severity,
                    metadataJson = metadataJson
                )
            )
            return delegate.logEvent(eventType, description, severity, actorId, metadataJson)
        }

        override fun observeLogs(limit: Int): Flow<List<AuditLog>> = delegate.observeLogs(limit)
        override suspend fun purgeLogsOlderThan(days: Int): Result<Int> = delegate.purgeLogsOlderThan(days)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()

        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()

        storageService = StorageServiceImpl(context)
        encryptionService = TestAesEncryptionService()
        metadataService = MetadataServiceImpl(vaultDao)
        integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        realAuditLogService = AuditLogServiceImpl(auditDao)
        recordingAuditLogService = RecordingAuditLogService(realAuditLogService)
        exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        thumbnailService = ThumbnailServiceImpl(context, encryptionService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = recordingAuditLogService
        )
        imageImportService = ImageImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = vaultDao,
            auditLogService = recordingAuditLogService,
            thumbnailService = thumbnailService
        )

        val aesKeyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val aesKey: SecretKey = SecretKeySpec(aesKeyBytes, "AES")
        securityPreferences = SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { plain ->
                KeystoreHelper.encryptInternal(
                    plainText = plain,
                    base64Encode = { Base64.getEncoder().encodeToString(it) },
                    secretKeyProvider = { aesKey }
                )
            },
            decryptor = { enc ->
                KeystoreHelper.decryptInternal(
                    encryptedBase64 = enc,
                    base64Decode = { Base64.getDecoder().decode(it) },
                    secretKeyProvider = { aesKey }
                )
            }
        )
        securityPreferences.sessionTimeoutSeconds = 300

        sessionManager = SessionManager(SessionStorageServiceImpl())
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
    }

    @After
    fun tearDown() {
        storesToClear.forEach { runCatching { it.clear() } }
        storesToClear.clear()
        if (::db.isInitialized) {
            db.close()
        }
        Dispatchers.resetMain()
    }

    private fun <T : androidx.lifecycle.ViewModel> trackViewModel(vm: T): T {
        val store = ViewModelStore()
        store.put(UUID.randomUUID().toString(), vm)
        storesToClear.add(store)
        return vm
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15)
            }
        }
    }

    private fun assertNoRawQueryInAuditLogs(logs: List<AuditLog>, contextLabel: String) {
        assertTrue("Expected at least one audit log for $contextLabel", logs.isNotEmpty())
        logs.forEach { log ->
            assertFalse(
                "Raw query leaked into audit description ($contextLabel): ${log.description}",
                log.description.contains(SECRET_QUERY, ignoreCase = true)
            )
            assertFalse(
                "Raw query leaked into audit metadataJson ($contextLabel): ${log.metadataJson}",
                log.metadataJson.orEmpty().contains(SECRET_QUERY, ignoreCase = true)
            )
            assertFalse(
                "Raw query leaked into audit actorId ($contextLabel): ${log.actorId}",
                log.actorId.contains(SECRET_QUERY, ignoreCase = true)
            )
        }
    }

    @Test
    fun `universal search logs category query length and result count without raw query text`() = runBlocking {
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Document(
                metadata = BaseVaultItem(
                    id = "doc-match",
                    category = VaultCategoryType.DOCUMENTS,
                    title = "Tax $SECRET_QUERY Filing",
                    displayName = "Tax $SECRET_QUERY Filing.pdf",
                    status = VaultItemStatus.ACTIVE
                ),
                documentType = DocumentType.PDF
            )
        )
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Password(
                metadata = BaseVaultItem(
                    id = "pw-match",
                    category = VaultCategoryType.PASSWORDS,
                    title = "Portal $SECRET_QUERY",
                    displayName = "Portal $SECRET_QUERY",
                    status = VaultItemStatus.ACTIVE
                ),
                username = "alice"
            )
        )
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Document(
                metadata = BaseVaultItem(
                    id = "doc-other",
                    category = VaultCategoryType.DOCUMENTS,
                    title = "Unrelated Receipt",
                    displayName = "Unrelated Receipt.pdf",
                    status = VaultItemStatus.ACTIVE
                ),
                documentType = DocumentType.PDF
            )
        )

        val vm = trackViewModel(
            UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = recordingAuditLogService,
                ioDispatcher = testDispatcher
            )
        )

        withTimeout(3_000L) {
            vm.searchResults.first { it.values.flatten().size == 3 }
        }

        vm.setSearchQuery(SECRET_QUERY)
        val unfilteredResults = withTimeout(3_000L) {
            vm.searchResults.first { results ->
                val flat = results.values.flatten()
                flat.size == 2 && flat.all { it.title.contains(SECRET_QUERY) }
            }.values.flatten()
        }
        assertEquals(2, unfilteredResults.size)

        vm.setFilters(SearchFilters(selectedCategory = VaultCategoryType.DOCUMENTS))
        val filteredResults = withTimeout(3_000L) {
            vm.searchResults.first { results ->
                val flat = results.values.flatten()
                flat.size == 1 && flat.first().id == "doc-match"
            }.values.flatten()
        }
        assertEquals(1, filteredResults.size)
        assertEquals("doc-match", filteredResults.first().id)

        awaitCondition {
            recordingAuditLogService.recordedLogs.count { it.eventType == AuditEventType.SEARCH_PERFORMED } >= 2 &&
                realAuditLogService.observeLogs(50).first().count { it.eventType == AuditEventType.SEARCH_PERFORMED } >= 2
        }

        val memorySearchLogs = recordingAuditLogService.recordedLogs.filter { it.eventType == AuditEventType.SEARCH_PERFORMED }
        val persistedSearchLogs = realAuditLogService.observeLogs(50).first().filter { it.eventType == AuditEventType.SEARCH_PERFORMED }

        assertEquals(2, memorySearchLogs.size)
        assertEquals(2, persistedSearchLogs.size)
        assertNoRawQueryInAuditLogs(recordingAuditLogService.recordedLogs, "UniversalSearch in-memory")
        assertNoRawQueryInAuditLogs(persistedSearchLogs, "UniversalSearch persisted")

        val allMetadata = JSONObject(memorySearchLogs[0].metadataJson!!)
        assertEquals("UNIVERSAL_SEARCH", allMetadata.getString("screen"))
        assertEquals("ALL", allMetadata.getString("category"))
        assertEquals(SECRET_QUERY.length, allMetadata.getInt("queryLength"))
        assertEquals(2, allMetadata.getInt("resultCount"))

        val docsMetadata = JSONObject(memorySearchLogs[1].metadataJson!!)
        assertEquals("UNIVERSAL_SEARCH", docsMetadata.getString("screen"))
        assertEquals(VaultCategoryType.DOCUMENTS.name, docsMetadata.getString("category"))
        assertEquals(SECRET_QUERY.length, docsMetadata.getInt("queryLength"))
        assertEquals(1, docsMetadata.getInt("resultCount"))

        vm.onSearchScreenDisposed()
    }

    @Test
    fun `image vault search logs category query length and result count without raw query text`() = runBlocking {
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Image(
                metadata = BaseVaultItem(
                    id = "img-match-1",
                    category = VaultCategoryType.IMAGES,
                    title = "Scan $SECRET_QUERY One",
                    displayName = "scan_${SECRET_QUERY}_1.jpg",
                    status = VaultItemStatus.ACTIVE
                )
            )
        )
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Image(
                metadata = BaseVaultItem(
                    id = "img-match-2",
                    category = VaultCategoryType.IMAGES,
                    title = "Photo",
                    displayName = "photo.jpg",
                    notes = "Tagged $SECRET_QUERY",
                    status = VaultItemStatus.ACTIVE
                )
            )
        )
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Image(
                metadata = BaseVaultItem(
                    id = "img-other",
                    category = VaultCategoryType.IMAGES,
                    title = "Vacation",
                    displayName = "beach.jpg",
                    status = VaultItemStatus.ACTIVE
                )
            )
        )

        val vm = trackViewModel(
            ImageGalleryViewModel(
                imageImportService = imageImportService,
                storageRepository = storageRepository,
                metadataService = metadataService,
                trashService = trashService,
                exportService = exportService,
                auditLogService = recordingAuditLogService,
                thumbnailService = thumbnailService,
                integrityService = integrityService,
                sessionManager = sessionManager,
                cacheCleanupDispatcher = testDispatcher
            )
        )

        withTimeout(3_000L) {
            vm.galleryState.first { it is ImageGalleryState.Success && it.items.size == 3 }
        }

        vm.updateSearchQuery(SECRET_QUERY)

        val state = withTimeout(3_000L) {
            vm.galleryState.first { it is ImageGalleryState.Success && it.items.size == 2 } as ImageGalleryState.Success
        }
        assertNotNull(state)
        assertEquals(2, state.items.size)

        awaitCondition {
            recordingAuditLogService.recordedLogs.any { it.eventType == AuditEventType.SEARCH_PERFORMED } &&
                realAuditLogService.observeLogs(50).first().any { it.eventType == AuditEventType.SEARCH_PERFORMED }
        }

        val memorySearchLogs = recordingAuditLogService.recordedLogs.filter { it.eventType == AuditEventType.SEARCH_PERFORMED }
        val persistedSearchLogs = realAuditLogService.observeLogs(50).first().filter { it.eventType == AuditEventType.SEARCH_PERFORMED }

        assertEquals(1, memorySearchLogs.size)
        assertEquals(1, persistedSearchLogs.size)
        assertNoRawQueryInAuditLogs(recordingAuditLogService.recordedLogs, "ImageVault in-memory")
        assertNoRawQueryInAuditLogs(persistedSearchLogs, "ImageVault persisted")

        val metadata = JSONObject(memorySearchLogs.single().metadataJson!!)
        assertEquals("IMAGE_VAULT", metadata.getString("screen"))
        assertEquals(VaultCategoryType.IMAGES.name, metadata.getString("category"))
        assertEquals(SECRET_QUERY.length, metadata.getInt("queryLength"))
        assertEquals(2, metadata.getInt("resultCount"))
    }

    @Test
    fun `password vault search logs category query length and result count without raw query text`() = runBlocking {
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Password(
                metadata = BaseVaultItem(
                    id = "pw-match",
                    category = VaultCategoryType.PASSWORDS,
                    title = "Corp $SECRET_QUERY SSO",
                    displayName = "Corp $SECRET_QUERY SSO",
                    status = VaultItemStatus.ACTIVE
                ),
                username = "employee@corp.example",
                email = "employee@corp.example"
            )
        )
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Password(
                metadata = BaseVaultItem(
                    id = "pw-other",
                    category = VaultCategoryType.PASSWORDS,
                    title = "Home Router",
                    displayName = "Home Router",
                    status = VaultItemStatus.ACTIVE
                ),
                username = "admin",
                email = "admin@home.local"
            )
        )

        val vm = trackViewModel(
            PasswordVaultViewModel(
                vaultDao = db.vaultDao(),
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = recordingAuditLogService,
                exportService = exportService,
                ioDispatcher = testDispatcher
            )
        )

        withTimeout(3_000L) {
            vm.uiState.first { it is PasswordVaultUiState.Success && it.items.size == 2 }
        }

        vm.setSearchQuery(SECRET_QUERY)

        val state = withTimeout(3_000L) {
            vm.uiState.first { it is PasswordVaultUiState.Success && it.items.size == 1 } as PasswordVaultUiState.Success
        }
        assertNotNull(state)
        assertEquals(1, state.items.size)
        assertEquals("pw-match", state.items.first().metadata.id)

        awaitCondition {
            recordingAuditLogService.recordedLogs.any { it.eventType == AuditEventType.SEARCH_PERFORMED } &&
                realAuditLogService.observeLogs(50).first().any { it.eventType == AuditEventType.SEARCH_PERFORMED }
        }

        val memorySearchLogs = recordingAuditLogService.recordedLogs.filter { it.eventType == AuditEventType.SEARCH_PERFORMED }
        val persistedSearchLogs = realAuditLogService.observeLogs(50).first().filter { it.eventType == AuditEventType.SEARCH_PERFORMED }

        assertEquals(1, memorySearchLogs.size)
        assertEquals(1, persistedSearchLogs.size)
        assertNoRawQueryInAuditLogs(recordingAuditLogService.recordedLogs, "PasswordVault in-memory")
        assertNoRawQueryInAuditLogs(persistedSearchLogs, "PasswordVault persisted")

        val metadata = JSONObject(memorySearchLogs.single().metadataJson!!)
        assertEquals("PASSWORD_VAULT", metadata.getString("screen"))
        assertEquals(VaultCategoryType.PASSWORDS.name, metadata.getString("category"))
        assertEquals(SECRET_QUERY.length, metadata.getInt("queryLength"))
        assertEquals(1, metadata.getInt("resultCount"))
    }

    @Test
    fun `legacy stored audit log entries without metadataJson remain readable`() = runBlocking {
        db.auditLogDao().insertLog(
            AuditLogEntity(
                id = "legacy-search-log-1",
                timestamp = 1_700_000_000_000L,
                eventType = AuditEventType.SEARCH_PERFORMED.name,
                description = "Legacy search audit entry",
                actorId = "SYSTEM",
                severity = AuditLogSeverity.INFO.name,
                metadataJson = null
            )
        )

        val logs = realAuditLogService.observeLogs(10).first()
        assertEquals(1, logs.size)
        assertEquals("legacy-search-log-1", logs.first().id)
        assertEquals(AuditEventType.SEARCH_PERFORMED, logs.first().eventType)
        assertEquals("Legacy search audit entry", logs.first().description)
        assertEquals(null, logs.first().metadataJson)
    }
}

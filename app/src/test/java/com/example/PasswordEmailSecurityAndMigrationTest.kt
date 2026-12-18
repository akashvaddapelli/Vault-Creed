package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.VaultSensitiveDataMigrator
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.TrashRetentionPolicy
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailContentPayload
import com.example.security.KeystoreHelper
import com.example.security.SessionManager
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.vault.email.EmailVaultViewModel
import com.example.ui.vault.password.PasswordVaultUiState
import com.example.ui.vault.password.PasswordVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PasswordEmailSecurityAndMigrationTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var encryptionService: EncryptionServiceImpl
    private lateinit var storageService: StorageServiceImpl
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var securityPreferences: SecurityPreferences
    private lateinit var sessionManager: SessionManager

    private val testDispatcher = UnconfinedTestDispatcher()
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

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
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearRequested) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                pending.clear()
            }
        }
    }

    private fun deleteDatabaseFiles() {
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun <T : androidx.lifecycle.ViewModel> trackViewModel(vm: T): T {
        vm.viewModelScope.coroutineContext[Job]?.let { trackedViewModelJobs.add(it) }
        val store = ViewModelStore()
        store.put(UUID.randomUUID().toString(), vm)
        viewModelStores.add(store)
        return vm
    }

    private suspend fun <T> awaitCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> T?): T {
        return withTimeout(timeoutMs) {
            while (true) {
                val res = predicate()
                if (res != null) return@withTimeout res
                delay(20L)
            }
            @Suppress("UNCHECKED_CODE")
            error("Unreachable")
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()

        db = VaultDatabase.getInstance(context)
        encryptionService = EncryptionServiceImpl()
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(db.vaultDao(), encryptionService)
        integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        trashService = TrashServiceImpl(db.vaultDao(), metadataService, storageService)
        auditLogService = AuditLogServiceImpl(db.auditLogDao())
        exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )

        val aesKeyBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val aesKey: SecretKey = SecretKeySpec(aesKeyBytes, "AES")
        securityPreferences = SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { value ->
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, aesKey)
                val iv = cipher.iv
                val enc = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(iv + enc)
            },
            decryptor = { encoded ->
                val combined = Base64.getDecoder().decode(encoded)
                val iv = combined.copyOfRange(0, 12)
                val enc = combined.copyOfRange(12, combined.size)
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, aesKey, javax.crypto.spec.GCMParameterSpec(128, iv))
                KeystoreHelper.DecryptionResult.Success(String(cipher.doFinal(enc), Charsets.UTF_8))
            }
        )
        securityPreferences.sessionTimeoutSeconds = 300
        sessionManager = SessionManager(SessionStorageServiceImpl()).apply {
            startApplicationSession()
            startVaultSession()
        }
    }

    @After
    fun tearDown() {
        runCatching {
            viewModelStores.forEach { it.clear() }
            viewModelStores.clear()
            val jobs = trackedViewModelJobs.toList()
            trackedViewModelJobs.clear()
            runBlocking {
                withTimeout(5_000L) {
                    jobs.forEach { it.join() }
                }
            }
            VaultDatabase.closeAndClearInstance()
            deleteDatabaseFiles()
            File(context.filesDir, "vault").deleteRecursively()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun `legacy ENCRYPTED password item is healed on load and deleted cleanly`() = runBlocking {
        val itemId = "stuck-encrypted-pw-1"
        val secretBytes = "LegacyStuckSecret!1".toByteArray(Charsets.UTF_8)
        val encrypted = encryptionService.encrypt(secretBytes).getOrThrow()
        // writeEncryptedPayload intentionally leaves lifecycle state ENCRYPTED (reproducing legacy bug)
        storageService.writeEncryptedPayload(itemId, encrypted).getOrThrow()
        assertEquals(VaultFileLifecycleState.ENCRYPTED, storageService.getLifecycleState(itemId))

        val payload = VaultItemPayload.Password(
            metadata = BaseVaultItem(
                id = itemId,
                category = VaultCategoryType.PASSWORDS,
                title = "Legacy Stuck Entry",
                displayName = "Legacy Stuck Entry",
                status = VaultItemStatus.ACTIVE,
                notes = "Stuck note"
            ),
            websiteUrl = "https://stuck.example.org",
            username = "stuck_user",
            email = "stuck@example.org",
            encryptedPasswordRef = itemId,
            recoveryEmail = "stuck.rec@example.org"
        )
        metadataService.saveMetadataWithPayload(payload).getOrThrow()

        val vm = trackViewModel(
            PasswordVaultViewModel(
                vaultDao = db.vaultDao(),
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = auditLogService,
                exportService = exportService,
                ioDispatcher = testDispatcher,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager
            )
        )

        val loadedItem = awaitCondition {
            val state = vm.uiState.value as? PasswordVaultUiState.Success
            state?.items?.firstOrNull { it.metadata.id == itemId }
        }
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(itemId))

        vm.clearNotice()
        vm.moveToTrash(listOf(loadedItem))
        val notice = awaitCondition { vm.userNotice.value }
        assertTrue("Expected Recently deleted notice, got: $notice", notice.contains("Recently deleted"))
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(itemId))
    }

    @Test
    fun `moveToTrash failure shows error notice and never claims Recently deleted`() = runBlocking {
        val failingTrashService = object : TrashService {
            override suspend fun moveToTrash(itemId: String): Result<Unit> =
                Result.failure(IllegalStateException("Simulated trash failure"))
            override suspend fun restoreFromTrash(itemId: String): Result<Unit> = Result.success(Unit)
            override suspend fun permanentlyDelete(itemId: String): Result<Unit> = Result.success(Unit)
            override suspend fun emptyTrash(): Result<Int> = Result.success(0)
            override fun observeTrashedItems(): Flow<List<BaseVaultItem>> = kotlinx.coroutines.flow.flowOf(emptyList())
            override suspend fun applyRetentionPolicy(policy: TrashRetentionPolicy): Result<Int> = Result.success(0)
        }

        val vm = trackViewModel(
            PasswordVaultViewModel(
                vaultDao = db.vaultDao(),
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = failingTrashService,
                auditLogService = auditLogService,
                exportService = exportService,
                ioDispatcher = testDispatcher,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager
            )
        )

        vm.savePassword(
            existingItemId = null,
            title = "Failing Trash Test",
            username = "fail_user",
            email = "fail@example.org",
            passwordText = "FailPass!123",
            websiteUrl = "https://fail.example.org",
            recoveryEmail = "",
            notes = "",
            tags = emptyList(),
            strengthLabel = "Strong"
        )

        val item = awaitCondition {
            (vm.uiState.value as? PasswordVaultUiState.Success)?.items?.firstOrNull {
                it.metadata.title == "Failing Trash Test"
            }
        }

        vm.clearNotice()
        vm.moveToTrash(listOf(item))

        val notice = awaitCondition { vm.userNotice.value }
        assertFalse("Must NOT falsely claim moved to Recently deleted on failure: $notice", notice.contains("moved to Recently deleted"))
        assertTrue("Expected failure error notice, got: $notice", notice.contains("Failed to move"))
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(item.metadata.id).getOrThrow()?.status)

        val deletedAuditLogs = db.auditLogDao().getAuditLogs(100).first()
            .filter { it.eventType == AuditEventType.PASSWORD_DELETED.name }
        assertTrue("No PASSWORD_DELETED audit log should be written when moveToTrash fails", deletedAuditLogs.isEmpty())
    }

    @Test
    fun `legacy plaintext password and email rows migrate once after unlock with zero plaintext left in Room`() = runBlocking {
        val pwId = "legacy-pw-v2"
        val pwSecret = "LegacySecretPwd!99"
        val pwEnc = encryptionService.encrypt(pwSecret.toByteArray(Charsets.UTF_8)).getOrThrow()
        storageService.writeEncryptedPayload(pwId, pwEnc).getOrThrow()
        storageService.updateLifecycleState(pwId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val legacyPwEntity = VaultItemEntity(
            id = pwId,
            title = "Legacy Portal",
            displayName = "Legacy Portal",
            category = VaultCategoryType.PASSWORDS.name,
            createdAt = 1_700_000_000_000L,
            modifiedAt = 1_700_000_000_000L,
            isFavorite = false,
            isPinned = false,
            sizeBytes = pwSecret.length.toLong(),
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "LEGACY_PW_NOTE_SECRET_111",
            description = "",
            ownerId = "local_user",
            createdBy = "local_user",
            lastModifiedBy = "local_user",
            checksum = null,
            checksumAlgorithm = "SHA-256",
            hasThumbnail = false,
            thumbnailVersion = 0,
            lastOpenedAt = null,
            lastViewedAt = null,
            lastExportedAt = null,
            tagsJson = "[]",
            permissionsJson = "[]",
            payloadType = "PASSWORD",
            payloadMetadataJson = JSONObject().apply {
                put("websiteUrl", "https://legacy-portal.example.org")
                put("username", "legacy_pw_user_77")
                put("email", "legacy.pw.login@example.org")
                put("encryptedPasswordRef", pwId)
                put("recoveryEmail", "legacy.pw.recovery@example.org")
                put("passwordStrength", "Strong")
                put("strengthScorePlaceholder", 4)
                put("passwordFingerprint", "fp123")
                put("categoryName", "Finance")
                put("collectionsJson", "[]")
                put("expiryIntervalDays", 0L)
                put("historyJson", "[]")
            }.toString()
        )
        db.vaultDao().insertOrUpdateItem(legacyPwEntity)

        val emailId = "legacy-email-v2"
        val emailContent = EmailContentPayload(
            emailAddress = "legacy.mailbox@example.org",
            displayName = "Legacy Mailbox",
            provider = "ProtonMail",
            recoveryEmail = "legacy.email.recovery@example.org",
            notes = "LEGACY_EMAIL_BODY_NOTE_222"
        )
        val emailEnc = encryptionService.encrypt(emailContent.toJsonString().toByteArray(Charsets.UTF_8)).getOrThrow()
        storageService.writeEncryptedPayload(emailId, emailEnc).getOrThrow()
        storageService.updateLifecycleState(emailId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val legacyEmailEntity = VaultItemEntity(
            id = emailId,
            title = "Legacy Mailbox",
            displayName = "Legacy Mailbox",
            category = VaultCategoryType.EMAILS.name,
            createdAt = 1_700_000_000_000L,
            modifiedAt = 1_700_000_000_000L,
            isFavorite = false,
            isPinned = false,
            sizeBytes = 128L,
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "",
            description = "",
            ownerId = "local_user",
            createdBy = "local_user",
            lastModifiedBy = "local_user",
            checksum = null,
            checksumAlgorithm = "SHA-256",
            hasThumbnail = false,
            thumbnailVersion = 0,
            lastOpenedAt = null,
            lastViewedAt = null,
            lastExportedAt = null,
            tagsJson = "[]",
            permissionsJson = "[]",
            payloadType = "EMAIL",
            payloadMetadataJson = JSONObject().apply {
                put("emailAddress", "legacy.mailbox@example.org")
                put("accountName", "Legacy Mailbox")
                put("provider", "ProtonMail")
                put("recoveryEmail", "legacy.email.recovery@example.org")
                put("threadCount", 1)
            }.toString()
        )
        db.vaultDao().insertOrUpdateItem(legacyEmailEntity)

        // Confirm legacy DB bytes contain plaintext BEFORE unlock migration
        VaultDatabase.checkpointIfOpen(context)
        val preMigrationDbBytes = context.getDatabasePath("vault_metadata.db").readBytes()
        assertTrue(containsBytes(preMigrationDbBytes, "legacy_pw_user_77".toByteArray()))
        assertTrue(containsBytes(preMigrationDbBytes, "legacy.mailbox@example.org".toByteArray()))

        // Migrate once (representing first unlock)
        val migratedFirst = VaultSensitiveDataMigrator.migrateLegacyPlaintextRowsIfNeeded(
            vaultDao = db.vaultDao(),
            encryptionService = encryptionService,
            storageRepository = storageRepository
        )
        assertEquals(2, migratedFirst)

        // Running migration again must be a no-op
        val migratedSecond = VaultSensitiveDataMigrator.migrateLegacyPlaintextRowsIfNeeded(
            vaultDao = db.vaultDao(),
            encryptionService = encryptionService,
            storageRepository = storageRepository
        )
        assertEquals(0, migratedSecond)

        // Reclaim freed SQLite pages so raw file verification has no deleted-page remnants
        db.openHelper.writableDatabase.execSQL("VACUUM")
        VaultDatabase.checkpointIfOpen(context)

        val sensitiveMarkers = listOf(
            "legacy_pw_user_77",
            "legacy.pw.login@example.org",
            "https://legacy-portal.example.org",
            "legacy.pw.recovery@example.org",
            "LEGACY_PW_NOTE_SECRET_111",
            "legacy.mailbox@example.org",
            "legacy.email.recovery@example.org"
        ).map { it.toByteArray(Charsets.UTF_8) }

        val migratedPwEntity = db.vaultDao().getItemById(pwId)!!
        val migratedEmailEntity = db.vaultDao().getItemById(emailId)!!
        val postMigrationDbBytes = context.getDatabasePath("vault_metadata.db").readBytes()

        sensitiveMarkers.forEach { marker ->
            assertFalse(
                "Plaintext marker found in migrated Password Room row: ${String(marker)}",
                containsBytes(
                    (migratedPwEntity.notes + "\n" + migratedPwEntity.payloadMetadataJson).toByteArray(),
                    marker
                )
            )
            assertFalse(
                "Plaintext marker found in migrated Email Room row: ${String(marker)}",
                containsBytes(
                    (migratedEmailEntity.notes + "\n" + migratedEmailEntity.payloadMetadataJson).toByteArray(),
                    marker
                )
            )
            assertFalse(
                "Plaintext marker found in vault_metadata.db after VACUUM: ${String(marker)}",
                containsBytes(postMigrationDbBytes, marker)
            )
        }

        // Reopen Room database & verify zero data loss after migration
        VaultDatabase.closeAndClearInstance()
        db = VaultDatabase.getInstance(context)
        metadataService = MetadataServiceImpl(db.vaultDao(), encryptionService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService),
            trashService = TrashServiceImpl(db.vaultDao(), metadataService, storageService),
            auditLogService = AuditLogServiceImpl(db.auditLogDao())
        )

        val hydratedPw = metadataService.getPayload(pwId).getOrThrow() as VaultItemPayload.Password
        assertEquals("legacy_pw_user_77", hydratedPw.username)
        assertEquals("legacy.pw.login@example.org", hydratedPw.email)
        assertEquals("https://legacy-portal.example.org", hydratedPw.websiteUrl)
        assertEquals("legacy.pw.recovery@example.org", hydratedPw.recoveryEmail)
        assertEquals("LEGACY_PW_NOTE_SECRET_111", hydratedPw.metadata.notes)
        assertEquals(pwSecret, String(storageRepository.getItemRawBytes(pwId).getOrThrow(), Charsets.UTF_8))

        val hydratedEmail = metadataService.getPayload(emailId).getOrThrow() as VaultItemPayload.Email
        assertEquals("legacy.mailbox@example.org", hydratedEmail.emailAddress)
        assertEquals("legacy.email.recovery@example.org", hydratedEmail.recoveryEmail)

        // Verify PasswordVaultViewModel search & reveal work from decrypted in-memory payload
        val pwVm = trackViewModel(
            PasswordVaultViewModel(
                vaultDao = db.vaultDao(),
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = auditLogService,
                exportService = exportService,
                ioDispatcher = testDispatcher,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager
            )
        )
        pwVm.setSearchQuery("legacy_pw_user_77")
        val pwSearchHit = awaitCondition {
            (pwVm.uiState.value as? PasswordVaultUiState.Success)?.items?.firstOrNull { it.metadata.id == pwId }
        }
        assertEquals("legacy.pw.login@example.org", pwSearchHit.email)
        pwVm.openDetailModal(pwSearchHit)
        pwVm.revealPassword()
        val revealed = awaitCondition { pwVm.decryptedPassword.value }
        assertEquals(pwSecret, revealed)

        // Verify EmailVaultViewModel decrypted summaries & search work in memory and purge on lock
        val emailImportService = EmailImportServiceImpl(context, storageRepository, metadataService, auditLogService)
        val emailVm = trackViewModel(
            EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = storageRepository,
                vaultDao = db.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager,
                securityPreferences = securityPreferences,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher
            )
        )
        val emailCollectJob = launch(testDispatcher) { emailVm.emails.collect {} }
        try {
            val summary = awaitCondition { emailVm.decryptedSummaries.value[emailId] }
            assertEquals("legacy.mailbox@example.org", summary.emailAddress)
            assertEquals("legacy.email.recovery@example.org", summary.recoveryEmail)

            emailVm.setSearchQuery("legacy.mailbox@example.org")
            val filteredEmail = awaitCondition { emailVm.emails.value.firstOrNull { it.id == emailId } }
            assertEquals("Legacy Mailbox", filteredEmail.title)

            // Verify UniversalSearchViewModel finds migrated password & email by encrypted fields while unlocked
            val searchVm = trackViewModel(
                UniversalSearchViewModel(
                    storageRepository = storageRepository,
                    metadataService = metadataService,
                    securityPreferences = securityPreferences,
                    sessionManager = sessionManager,
                    auditLogService = auditLogService,
                    ioDispatcher = testDispatcher,
                    encryptionService = encryptionService
                )
            )
            searchVm.setSearchQuery("legacy-portal.example.org")
            val universalPwHit = awaitCondition {
                searchVm.searchResults.value[VaultCategoryType.PASSWORDS]?.firstOrNull { it.id == pwId }
            }
            assertEquals("Legacy Portal", universalPwHit.title)

            searchVm.setSearchQuery("legacy.email.recovery@example.org")
            val universalEmailHit = awaitCondition {
                searchVm.searchResults.value[VaultCategoryType.EMAILS]?.firstOrNull { it.id == emailId }
            }
            assertEquals("Legacy Mailbox", universalEmailHit.title)

            // Locking session must clear all in-memory decrypted summaries & search state
            sessionManager.lockVaultSessionNow()
            awaitCondition { if (emailVm.decryptedSummaries.value.isEmpty()) Unit else null }
            assertNull(emailVm.activeEmailContent.value)
            awaitCondition { if (searchVm.searchResults.value.isEmpty()) Unit else null }
        } finally {
            emailCollectJob.cancel()
        }
    }
}

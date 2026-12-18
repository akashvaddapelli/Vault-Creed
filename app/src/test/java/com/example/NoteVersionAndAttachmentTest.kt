package com.example

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageHealthServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.StorageStatisticsServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.vault.document.DocumentImportServiceImpl
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import com.example.data.vault.note.NoteImportServiceImpl
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.note.model.NoteVersion
import com.example.security.KeystoreHelper
import com.example.security.SessionManager
import com.example.ui.search.SearchFilters
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.vault.VaultHomeScreen
import com.example.ui.vault.document.DocumentVaultViewModel
import com.example.ui.vault.email.AttachmentViewerState
import com.example.ui.vault.email.EmailVaultViewModel
import com.example.ui.vault.note.NotesVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NoteVersionAndAttachmentTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var encryptionService: TestAesEncryptionService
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
    private val tempFiles = mutableListOf<File>()
    private val storesToClear = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    private inline fun <reified T : ViewModel> trackVm(crossinline creator: () -> T): T {
        val store = ViewModelStore()
        storesToClear.add(store)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <M : ViewModel> create(modelClass: Class<M>): M = creator() as M
        }
        return ViewModelProvider(store, factory)[T::class.java].also { vm ->
            vm.viewModelScope.coroutineContext[Job]?.let { trackedViewModelJobs.add(it) }
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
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

    private class TestAesEncryptionService : EncryptionService {
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { (it + 19).toByte() }, "AES")

        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> = runCatching {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            iv + cipher.doFinal(plaintext)
        }

        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> = runCatching {
            val iv = ciphertext.copyOfRange(0, 12)
            val payload = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(payload)
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private fun deleteOnDiskDbFiles() {
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun initStackWithDb(database: VaultDatabase) {
        db = database
        encryptionService = TestAesEncryptionService()
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(db.vaultDao())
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
    }

    private suspend fun <T> awaitCondition(
        timeoutMs: Long = 5_000L,
        producer: () -> T,
        predicate: (T) -> Boolean
    ): T {
        return withTimeout(timeoutMs) {
            while (true) {
                val value = producer()
                if (predicate(value)) return@withTimeout value
                delay(20L)
            }
            @Suppress("UNREACHABLE_CODE")
            producer()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        VaultDatabase.closeAndClearInstance()
        deleteOnDiskDbFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()

        val inMemoryDb = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        initStackWithDb(inMemoryDb)

        securityPreferences = SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { it },
            decryptor = { KeystoreHelper.DecryptionResult.Success(it) }
        )
        securityPreferences.sessionTimeoutSeconds = 300
        sessionManager = SessionManager.getInstance(context)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        ShadowStatFs.registerStats(context.filesDir.absolutePath, 1_000_000, 500_000, 400_000)
    }

    @After
    fun tearDown() {
        try {
            storesToClear.forEach { it.clear() }
            storesToClear.clear()
            val jobs = trackedViewModelJobs.toList()
            trackedViewModelJobs.clear()
            runBlocking {
                withTimeout(5_000L) {
                    jobs.forEach { it.join() }
                }
            }
            tempFiles.forEach { it.delete() }
            tempFiles.clear()
            if (::sessionManager.isInitialized) {
                sessionManager.lockApplicationSessionNow()
            }
            VaultDatabase.closeAndClearInstance()
            if (::db.isInitialized && db.isOpen) {
                db.close()
            }
            if (::context.isInitialized) {
                deleteOnDiskDbFiles()
                File(context.filesDir, "vault").deleteRecursively()
                File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun noteVersionSnapshotsAreHiddenFromListsCountsAndSearchButPresentInHistoryAndRestore(): Unit = runBlocking {
        val noteImportService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryptionService,
            auditLogService = auditLogService
        )

        val initialNote = noteImportService.createNote(
            title = "Project Alpha Note",
            contentPayload = NoteContentPayload(
                markdownContent = "Original draft text v1",
                plainTextContent = "Original draft text v1",
                wordCount = 4,
                readingTimeEstimate = "1 min read"
            ),
            isFavorite = true
        ).getOrThrow()

        noteImportService.updateNote(
            itemId = initialNote.id,
            title = "Project Alpha Note",
            contentPayload = NoteContentPayload(
                markdownContent = "Updated body text v2",
                plainTextContent = "Updated body text v2",
                wordCount = 4,
                readingTimeEstimate = "1 min read"
            ),
            isFavorite = true,
            isPinned = false,
            tags = emptyList(),
            modificationSummary = "Second edit"
        ).getOrThrow()

        val v2Bytes = storageRepository.getItemRawBytes(initialNote.id).getOrThrow()
        val v2Versions = NoteContentPayload.fromJsonString(String(v2Bytes, Charsets.UTF_8)).versions

        noteImportService.updateNote(
            itemId = initialNote.id,
            title = "Project Alpha Note",
            contentPayload = NoteContentPayload(
                markdownContent = "Latest body text v3",
                plainTextContent = "Latest body text v3",
                wordCount = 4,
                readingTimeEstimate = "1 min read",
                versions = v2Versions
            ),
            isFavorite = true,
            isPinned = false,
            tags = emptyList(),
            modificationSummary = "Third edit"
        ).getOrThrow()

        // DB should retain the active note + 2 version snapshot rows safely marked
        val allEntities = db.vaultDao().getAllItemsSync()
        assertEquals(3, allEntities.size)
        val snapshotEntities = allEntities.filter { it.status == VaultItemStatus.VERSION_SNAPSHOT.name }
        assertEquals(2, snapshotEntities.size)
        snapshotEntities.forEach { entity ->
            val domain = VaultEntityMapper.toDomain(entity)
            assertTrue(domain.isVersionSnapshot)
            assertEquals(initialNote.id, domain.parentNoteId)
        }

        // NotesVaultViewModel active notes list excludes all snapshots
        val notesVm = trackVm {
            NotesVaultViewModel(
                noteImportService = noteImportService,
                storageRepository = storageRepository,
                vaultDao = db.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager
            )
        }
        val visibleNotes = awaitCondition(
            producer = { notesVm.notes.value },
            predicate = { it.size == 1 }
        )
        assertEquals(1, visibleNotes.size)
        assertEquals(initialNote.id, visibleNotes.single().id)

        // MetadataService category/favorite/recent observers exclude snapshots
        assertEquals(1, metadataService.observeMetadataByCategory(VaultCategoryType.NOTES).first().size)
        assertEquals(1, metadataService.observeMetadataByCategory(VaultCategoryType.RECENT).first().size)
        assertEquals(1, metadataService.observeMetadataByCategory(VaultCategoryType.FAVORITES).first().size)

        // StorageHealth & StorageStatistics exclude snapshots from counts and per-category NOTES totals
        val healthService = StorageHealthServiceImpl(context, db.vaultDao())
        val metrics = healthService.getStorageHealthMetrics().getOrThrow()
        assertEquals(1, metrics.totalEncryptedItems)
        val activeNoteFileSize = File(File(context.filesDir, "vault/temp"), "${initialNote.id}.enc").length()
        assertEquals(activeNoteFileSize, metrics.categoryStorageBytes[VaultCategoryType.NOTES.name])

        val statsService = StorageStatisticsServiceImpl(db.vaultDao(), context)
        val stats = statsService.getVaultStatistics().getOrThrow()
        assertEquals(1, stats.totalItemCount)
        assertEquals(1, stats.categoryBreakdown[VaultCategoryType.NOTES.name]?.itemCount)

        // Universal Search & MetadataService.searchMetadata hide snapshots even when querying "Version 1 of"
        val searchVm = trackVm {
            UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = auditLogService,
                ioDispatcher = testDispatcher
            )
        }
        searchVm.setSearchQuery("Version 1 of")
        val snapshotQueryResults = awaitCondition(
            producer = { searchVm.searchResults.value },
            predicate = { !searchVm.isLoading.value }
        )
        assertTrue(snapshotQueryResults.isEmpty())
        assertTrue(metadataService.searchMetadata("Version 1 of").isEmpty())

        searchVm.setSearchQuery("Project Alpha")
        val alphaResults = awaitCondition(
            producer = { searchVm.searchResults.value.values.flatten() },
            predicate = { it.isNotEmpty() }
        )
        assertEquals(1, alphaResults.size)
        assertEquals(initialNote.id, alphaResults.single().id)

        // VaultHomeScreen shows "1 note" (not "4 notes") and never displays snapshot titles
        composeRule.setContent {
            VaultHomeScreen(
                onCategorySelected = {},
                onLockVault = {},
                sessionManager = sessionManager,
                securityPreferences = securityPreferences,
                vaultDaoOverride = db.vaultDao(),
                storageHealthServiceOverride = healthService
            )
        }
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("1 note").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("1 note").performScrollTo().assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Version 1 of Project Alpha Note")
                .fetchSemanticsNodes()
                .isEmpty()
        )

        // Version history is intact and restoring v1 works
        notesVm.selectNote(initialNote.id)
        val activeContent = awaitCondition(
            producer = { notesVm.activeNoteContent.value },
            predicate = { it != null && it.versions.size == 2 }
        )!!
        val v1 = activeContent.versions.first { it.versionNumber == 1 }
        notesVm.restoreVersion(v1)
        val restored = awaitCondition(
            producer = { notesVm.activeNoteContent.value },
            predicate = { it != null && it.markdownContent == "Original draft text v1" }
        )!!
        assertEquals("Original draft text v1", restored.markdownContent)
    }

    @Test
    fun emailAttachmentsAreHiddenFromDocumentsCountsAndSearchButResolveParentEmailAndOpen(): Unit = runBlocking {
        val emailImportService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )
        val docImportService = DocumentImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = db.vaultDao(),
            auditLogService = auditLogService
        )

        val createdEmail = emailImportService.createEmailAccount(
            displayName = "Finance Primary Mail",
            contentPayload = EmailContentPayload(
                emailAddress = "finance@example.com",
                displayName = "Finance Primary Mail",
                provider = "ProtonMail",
                recoveryEmail = "recovery@example.com"
            )
        ).getOrThrow()

        val tempAttachmentFile = File(context.cacheDir, "invoice_q4_secret.txt").also {
            tempFiles.add(it)
            it.writeText("Confidential Q4 Invoice Payload")
        }
        emailImportService.addAttachment(
            emailItemId = createdEmail.id,
            uri = Uri.fromFile(tempAttachmentFile),
            filename = "invoice_q4_secret.txt"
        ).getOrThrow()

        // DB should store the attachment with EMAIL_ATTACHMENT and parentEmailId
        val attachmentEntity = db.vaultDao().getAllItemsSync()
            .first { it.category == VaultCategoryType.EMAIL_ATTACHMENT.name }
        val attachmentDomain = VaultEntityMapper.toDomain(attachmentEntity)
        assertEquals(createdEmail.id, attachmentDomain.parentEmailId)

        // Documents vault must NOT see email attachments
        val documentVm = trackVm {
            DocumentVaultViewModel(
                documentImportService = docImportService,
                storageRepository = storageRepository,
                vaultDao = db.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager
            )
        }
        delay(100L)
        assertTrue(documentVm.activeDocuments.value.isEmpty())
        assertTrue(documentVm.filteredDocuments.value.isEmpty())

        // StorageHealth & StorageStatistics exclude attachments from DOCUMENTS and total item counts
        val healthService = StorageHealthServiceImpl(context, db.vaultDao())
        val metrics = healthService.getStorageHealthMetrics().getOrThrow()
        assertEquals(1, metrics.totalEncryptedItems)
        assertFalse(metrics.categoryStorageBytes.containsKey(VaultCategoryType.DOCUMENTS.name))

        val statsService = StorageStatisticsServiceImpl(db.vaultDao(), context)
        val stats = statsService.getVaultStatistics().getOrThrow()
        assertEquals(1, stats.totalItemCount)
        assertEquals(0, stats.categoryBreakdown[VaultCategoryType.DOCUMENTS.name]?.itemCount)
        assertEquals(0L, stats.categoryBreakdown[VaultCategoryType.DOCUMENTS.name]?.totalSizeBytes)
        assertEquals(1, stats.categoryBreakdown[VaultCategoryType.EMAILS.name]?.itemCount)

        // Search for attachment filename resolves parent email instead of attachment item
        val searchMetadataResults = metadataService.searchMetadata("invoice_q4_secret")
        assertEquals(1, searchMetadataResults.size)
        assertEquals(createdEmail.id, searchMetadataResults.single().id)
        assertEquals(VaultCategoryType.EMAILS, searchMetadataResults.single().category)

        val searchVm = trackVm {
            UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = auditLogService,
                ioDispatcher = testDispatcher
            )
        }
        searchVm.setSearchQuery("invoice_q4_secret.txt")
        val searchByAttachment = awaitCondition(
            producer = { searchVm.searchResults.value },
            predicate = { it.isNotEmpty() }
        )
        assertEquals(setOf(VaultCategoryType.EMAILS), searchByAttachment.keys)
        assertEquals(listOf(createdEmail.id), searchByAttachment[VaultCategoryType.EMAILS]?.map { it.id })

        // Filtering by DOCUMENTS must NOT leak the attachment or parent email
        searchVm.setFilters(SearchFilters(selectedCategory = VaultCategoryType.DOCUMENTS))
        val docFilteredResults = awaitCondition(
            producer = { searchVm.searchResults.value },
            predicate = { !searchVm.isLoading.value && it.isEmpty() }
        )
        assertTrue(docFilteredResults.isEmpty())

        // Opening the attachment from the email in EmailVaultViewModel works
        val emailVm = trackVm {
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
        }
        emailVm.selectEmail(createdEmail.id)
        val emailContent = awaitCondition(
            producer = { emailVm.activeEmailContent.value },
            predicate = { it != null && it.attachments.size == 1 }
        )!!
        emailVm.openAttachment(emailContent.attachments.single())
        val viewerState = awaitCondition(
            producer = { emailVm.activeAttachmentState.value },
            predicate = { it is AttachmentViewerState.TextPreview }
        ) as AttachmentViewerState.TextPreview
        assertEquals("Confidential Q4 Invoice Payload", viewerState.textContent)
    }

    @Test
    fun legacyDatabaseMigrationRetagsSnapshotsAndAttachmentsNonDestructively(): Unit = runBlocking {
        // Close initial in-memory DB so we can seed an authentic on-disk v1 SQLite database
        db.close()
        VaultDatabase.closeAndClearInstance()
        deleteOnDiskDbFiles()

        val diskEncryption = TestAesEncryptionService()
        val diskStorage = StorageServiceImpl(context)
        val noteId = "legacy-note-1"
        val snapshotId = "legacy-note-1_v1"
        val emailId = "legacy-email-1"
        val attachId = "legacy-attach-1"

        val legacyNoteV1Payload = NoteContentPayload(
            markdownContent = "Legacy v1 specification text",
            plainTextContent = "Legacy v1 specification text",
            wordCount = 4,
            readingTimeEstimate = "1 min read"
        )
        val legacyNoteLatestPayload = NoteContentPayload(
            markdownContent = "Legacy v2 specification text",
            plainTextContent = "Legacy v2 specification text",
            wordCount = 4,
            readingTimeEstimate = "1 min read",
            versions = listOf(
                NoteVersion(
                    versionNumber = 1,
                    timestamp = 1_700_000_000_000L,
                    modificationSummary = "Initial version",
                    encryptedContentRef = snapshotId
                )
            )
        )
        val legacyEmailPayload = EmailContentPayload(
            emailAddress = "legacy@example.com",
            displayName = "Legacy Thread",
            provider = "Gmail",
            recoveryEmail = "legacy-backup@example.com",
            attachments = listOf(
                EmailAttachment(
                    id = attachId,
                    filename = "legacy_contract.txt",
                    mimeType = "text/plain",
                    sizeBytes = 25L,
                    encryptedFileRef = attachId
                )
            )
        )

        diskStorage.writeEncryptedPayload(
            noteId,
            diskEncryption.encrypt(legacyNoteLatestPayload.toJsonString().toByteArray(Charsets.UTF_8)).getOrThrow()
        ).getOrThrow()
        diskStorage.writeEncryptedPayload(
            snapshotId,
            diskEncryption.encrypt(legacyNoteV1Payload.toJsonString().toByteArray(Charsets.UTF_8)).getOrThrow()
        ).getOrThrow()
        diskStorage.writeEncryptedPayload(
            emailId,
            diskEncryption.encrypt(legacyEmailPayload.toJsonString().toByteArray(Charsets.UTF_8)).getOrThrow()
        ).getOrThrow()
        diskStorage.writeEncryptedPayload(
            attachId,
            diskEncryption.encrypt("Signed legacy contract".toByteArray(Charsets.UTF_8)).getOrThrow()
        ).getOrThrow()

        // Let Room create clean v1 tables on disk, then close and insert raw legacy v1 rows directly via SQLiteDatabase
        VaultDatabase.getInstance(context).openHelper.writableDatabase
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()

        val dbFile = context.getDatabasePath("vault_metadata.db")
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { sqlite ->
            fun insertRow(entity: VaultItemEntity) {
                sqlite.execSQL(
                    """
                    INSERT INTO vault_items (
                        id, title, displayName, category, createdAt, modifiedAt, isFavorite, isPinned,
                        sizeBytes, securityProfileVersion, status, version, notes, description, ownerId,
                        createdBy, lastModifiedBy, checksum, checksumAlgorithm, hasThumbnail, thumbnailVersion,
                        lastOpenedAt, lastViewedAt, lastExportedAt, tagsJson, permissionsJson, payloadType,
                        payloadMetadataJson
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    arrayOf<Any?>(
                        entity.id, entity.title, entity.displayName, entity.category, entity.createdAt,
                        entity.modifiedAt, if (entity.isFavorite) 1 else 0, if (entity.isPinned) 1 else 0,
                        entity.sizeBytes, entity.securityProfileVersion, entity.status, entity.version,
                        entity.notes, entity.description, entity.ownerId, entity.createdBy,
                        entity.lastModifiedBy, entity.checksum, entity.checksumAlgorithm,
                        if (entity.hasThumbnail) 1 else 0, entity.thumbnailVersion, entity.lastOpenedAt,
                        entity.lastViewedAt, entity.lastExportedAt, entity.tagsJson, entity.permissionsJson,
                        entity.payloadType, entity.payloadMetadataJson
                    )
                )
            }

            val baseTime = 1_700_000_000_000L
            val notePayload = VaultItemPayload.Note(
                metadata = BaseVaultItem(
                    id = noteId,
                    title = "Legacy Spec",
                    displayName = "Legacy Spec",
                    category = VaultCategoryType.NOTES,
                    createdAt = baseTime,
                    modifiedAt = baseTime + 1000L,
                    status = VaultItemStatus.ACTIVE
                ),
                wordCount = 4
            )
            insertRow(VaultEntityMapper.toEntity(notePayload.metadata, notePayload))
            // Legacy snapshot row: saved under NOTES + GENERIC + ACTIVE with no isVersionSnapshot flag
            insertRow(
                VaultEntityMapper.toEntity(
                    BaseVaultItem(
                        id = snapshotId,
                        title = "Version 1 of Legacy Spec",
                        displayName = "Version 1 of Legacy Spec",
                        category = VaultCategoryType.NOTES,
                        createdAt = baseTime,
                        modifiedAt = baseTime,
                        status = VaultItemStatus.ACTIVE,
                        isVersionSnapshot = false,
                        parentNoteId = null
                    )
                ).copy(status = VaultItemStatus.ACTIVE.name, payloadMetadataJson = "{}")
            )
            val emailPayload = VaultItemPayload.Email(
                metadata = BaseVaultItem(
                    id = emailId,
                    title = "Legacy Thread",
                    displayName = "Legacy Thread",
                    category = VaultCategoryType.EMAILS,
                    createdAt = baseTime,
                    modifiedAt = baseTime,
                    status = VaultItemStatus.ACTIVE
                ),
                emailAddress = "legacy@example.com",
                accountName = "Legacy Thread",
                provider = "Gmail"
            )
            insertRow(VaultEntityMapper.toEntity(emailPayload.metadata, emailPayload))
            // Legacy attachment row: saved under DOCUMENTS + GENERIC + ACTIVE with no parentEmailId
            insertRow(
                VaultEntityMapper.toEntity(
                    BaseVaultItem(
                        id = attachId,
                        title = "legacy_contract.txt",
                        displayName = "legacy_contract.txt",
                        category = VaultCategoryType.DOCUMENTS,
                        createdAt = baseTime,
                        modifiedAt = baseTime,
                        status = VaultItemStatus.ACTIVE,
                        parentEmailId = null
                    )
                ).copy(category = VaultCategoryType.DOCUMENTS.name, payloadMetadataJson = "{}")
            )
        }

        // Reopen via VaultDatabase.getInstance -> triggers non-destructive onOpen legacy migration
        val migratedDb = VaultDatabase.getInstance(context)
        initStackWithDb(migratedDb)

        // Schema version is 2 (MIGRATION_1_2) and all 4 rows remain intact (zero data loss)
        val userVersion = migratedDb.openHelper.readableDatabase.query("PRAGMA user_version").use { c ->
            assertTrue(c.moveToFirst())
            c.getInt(0)
        }
        assertEquals(2, userVersion)

        val migratedRows = migratedDb.vaultDao().getAllItemsSync()
        assertEquals(4, migratedRows.size)

        val migratedSnapshot = migratedRows.first { it.id == snapshotId }
        assertEquals(VaultItemStatus.VERSION_SNAPSHOT.name, migratedSnapshot.status)
        val snapshotDomain = VaultEntityMapper.toDomain(migratedSnapshot)
        assertTrue(snapshotDomain.isVersionSnapshot)
        assertEquals(noteId, snapshotDomain.parentNoteId)

        val migratedAttachment = migratedRows.first { it.id == attachId }
        assertEquals(VaultCategoryType.EMAIL_ATTACHMENT.name, migratedAttachment.category)

        // Health & Stats hide migrated snapshot and attachment
        val healthMetrics = StorageHealthServiceImpl(context, migratedDb.vaultDao()).getStorageHealthMetrics().getOrThrow()
        assertEquals(2, healthMetrics.totalEncryptedItems) // 1 active note + 1 active email
        assertFalse(healthMetrics.categoryStorageBytes.containsKey(VaultCategoryType.DOCUMENTS.name))

        val stats = StorageStatisticsServiceImpl(migratedDb.vaultDao(), context).getVaultStatistics().getOrThrow()
        assertEquals(2, stats.totalItemCount)
        assertEquals(1, stats.categoryBreakdown[VaultCategoryType.NOTES.name]?.itemCount)
        assertEquals(1, stats.categoryBreakdown[VaultCategoryType.EMAILS.name]?.itemCount)
        assertEquals(0, stats.categoryBreakdown[VaultCategoryType.DOCUMENTS.name]?.itemCount)
        assertEquals(0L, stats.categoryBreakdown[VaultCategoryType.DOCUMENTS.name]?.totalSizeBytes)

        // NotesVaultViewModel hides legacy snapshot while still allowing history restore
        val noteImportService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryptionService,
            auditLogService = auditLogService
        )
        val notesVm = trackVm {
            NotesVaultViewModel(
                noteImportService = noteImportService,
                storageRepository = storageRepository,
                vaultDao = migratedDb.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager
            )
        }
        val visibleLegacyNotes = awaitCondition(
            producer = { notesVm.notes.value },
            predicate = { it.size == 1 }
        )
        assertEquals(noteId, visibleLegacyNotes.single().id)
        notesVm.selectNote(noteId)
        val loadedNote = awaitCondition(
            producer = { notesVm.activeNoteContent.value },
            predicate = { it != null && it.versions.size == 1 }
        )!!
        notesVm.restoreVersion(loadedNote.versions.single())
        val restoredNote = awaitCondition(
            producer = { notesVm.activeNoteContent.value },
            predicate = { it != null && it.markdownContent == "Legacy v1 specification text" }
        )!!
        assertEquals("Legacy v1 specification text", restoredNote.markdownContent)

        // DocumentVaultViewModel hides migrated attachment
        val docImportService = DocumentImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = migratedDb.vaultDao(),
            auditLogService = auditLogService
        )
        val docVm = trackVm {
            DocumentVaultViewModel(
                documentImportService = docImportService,
                storageRepository = storageRepository,
                vaultDao = migratedDb.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager
            )
        }
        delay(100L)
        assertTrue(docVm.activeDocuments.value.isEmpty())

        // UniversalSearchViewModel resolves legacy attachment to parent email & hides snapshot
        val searchVm = trackVm {
            UniversalSearchViewModel(
                storageRepository = storageRepository,
                metadataService = metadataService,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                auditLogService = auditLogService,
                ioDispatcher = testDispatcher
            )
        }
        searchVm.setSearchQuery("legacy_contract")
        val legacyAttachSearchResults = awaitCondition(
            producer = { searchVm.searchResults.value },
            predicate = { it.isNotEmpty() }
        )
        assertEquals(setOf(VaultCategoryType.EMAILS), legacyAttachSearchResults.keys)
        assertEquals(listOf(emailId), legacyAttachSearchResults[VaultCategoryType.EMAILS]?.map { it.id })

        // Backfilled parentEmailId is now persisted in metadata too
        assertEquals(emailId, metadataService.getMetadata(attachId).getOrThrow()?.parentEmailId)

        // EmailVaultViewModel opens migrated attachment cleanly
        val emailImportService = EmailImportServiceImpl(context, storageRepository, metadataService, auditLogService)
        val emailVm = trackVm {
            EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = storageRepository,
                vaultDao = migratedDb.vaultDao(),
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
        }
        emailVm.selectEmail(emailId)
        val loadedEmail = awaitCondition(
            producer = { emailVm.activeEmailContent.value },
            predicate = { it != null && it.attachments.size == 1 }
        )!!
        emailVm.openAttachment(loadedEmail.attachments.single())
        val opened = awaitCondition(
            producer = { emailVm.activeAttachmentState.value },
            predicate = { it is AttachmentViewerState.TextPreview }
        ) as AttachmentViewerState.TextPreview
        assertEquals("Signed legacy contract", opened.textContent)
    }
}

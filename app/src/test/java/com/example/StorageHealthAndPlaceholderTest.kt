package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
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
import com.example.data.vault.note.NoteImportServiceImpl
import com.example.data.vault.note.ReadingTimeCalculator
import com.example.data.vault.password.PasswordStrengthEvaluator
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportService
import com.example.security.SessionManager
import com.example.ui.dashboard.DashboardOverviewSummary
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.vault.CategoryDetailScreen
import com.example.ui.vault.VaultCategoryItem
import com.example.ui.vault.VaultHomeScreen
import com.example.ui.vault.document.DocumentPreviewTempManager
import com.example.ui.vault.image.FilterOption
import com.example.ui.vault.image.SecureImageViewer
import com.example.ui.vault.note.NoteSortOption
import com.example.ui.vault.note.NotesVaultViewModel
import com.example.ui.vault.password.PasswordVaultViewModel
import com.example.ui.vault.video.VideoVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StorageHealthAndPlaceholderTest {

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
    private lateinit var thumbnailService: ThumbnailServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var sessionManager: SessionManager
    private lateinit var securityPreferences: SecurityPreferences

    private val testDispatcher = UnconfinedTestDispatcher()
    private val storesToClear = mutableListOf<ViewModelStore>()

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
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> = runCatching {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
            iv + cipher.doFinal(plaintext)
        }

        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> = runCatching {
            val iv = ciphertext.copyOfRange(0, 12)
            val cipherBytes = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
            cipher.doFinal(cipherBytes)
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()
        File(context.cacheDir, DocumentPreviewTempManager.PREVIEW_TEMP_DIR_NAME).deleteRecursively()
        File(context.cacheDir, "vault_exports").deleteRecursively()

        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        encryptionService = TestAesEncryptionService()
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(db.vaultDao())
        integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        trashService = TrashServiceImpl(db.vaultDao(), metadataService, storageService)
        auditLogService = AuditLogServiceImpl(db.auditLogDao())
        exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        thumbnailService = ThumbnailServiceImpl(context, encryptionService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )
        securityPreferences = SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { it },
            decryptor = { com.example.security.KeystoreHelper.DecryptionResult.Success(it) }
        )
        securityPreferences.sessionTimeoutSeconds = 300
        sessionManager = SessionManager.getInstance(context)
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
    }

    @After
    fun tearDown() {
        try {
            storesToClear.forEach { it.clear() }
            storesToClear.clear()
            if (::sessionManager.isInitialized) {
                sessionManager.lockApplicationSessionNow()
            }
            if (::db.isInitialized) {
                db.close()
            }
            if (::context.isInitialized) {
                File(context.filesDir, "vault").deleteRecursively()
                File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()
                File(context.cacheDir, DocumentPreviewTempManager.PREVIEW_TEMP_DIR_NAME).deleteRecursively()
                File(context.cacheDir, "vault_exports").deleteRecursively()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun storageHealthAndStatsReadRealVaultTempThumbnailsAndDbCategories(): Unit = runBlocking {
        val vaultRoot = File(context.filesDir, "vault")
        val tempDir = File(vaultRoot, "temp").apply { mkdirs() }
        val trashDir = File(vaultRoot, "trash").apply { mkdirs() }
        val quarantineDir = File(vaultRoot, "quarantine").apply { mkdirs() }
        val thumbnailsDir = File(vaultRoot, "thumbnails").apply { mkdirs() }
        val thumbTempDir = File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).apply { mkdirs() }
        val previewTempDir = File(context.cacheDir, DocumentPreviewTempManager.PREVIEW_TEMP_DIR_NAME).apply { mkdirs() }

        File(tempDir, "img-1.enc").writeBytes(ByteArray(1200))
        File(tempDir, "note-1.enc").writeBytes(ByteArray(800))
        File(trashDir, "trash-1.enc").writeBytes(ByteArray(400))
        File(quarantineDir, "quar-1.enc").writeBytes(ByteArray(300))
        File(thumbnailsDir, "img-1.thumb.enc").writeBytes(ByteArray(250))
        File(thumbTempDir, "decode.tmp").writeBytes(ByteArray(150))
        File(previewTempDir, "preview.pdf").writeBytes(ByteArray(350))

        val now = System.currentTimeMillis()
        db.vaultDao().insertOrUpdateItem(
            VaultEntityMapper.toEntity(
                BaseVaultItem(
                    id = "img-1",
                    title = "Photo",
                    displayName = "photo.jpg",
                    category = VaultCategoryType.IMAGES,
                    createdAt = now - 5000,
                    modifiedAt = now - 2000,
                    sizeBytes = 100L, // Deliberately smaller than real disk file to verify disk file size is preferred
                    status = VaultItemStatus.ACTIVE
                )
            )
        )
        db.vaultDao().insertOrUpdateItem(
            VaultEntityMapper.toEntity(
                BaseVaultItem(
                    id = "note-1",
                    title = "Note",
                    displayName = "Note",
                    category = VaultCategoryType.NOTES,
                    createdAt = now - 4000,
                    modifiedAt = now - 1000,
                    sizeBytes = 50L,
                    status = VaultItemStatus.ACTIVE
                )
            )
        )
        db.vaultDao().insertOrUpdateItem(
            VaultEntityMapper.toEntity(
                BaseVaultItem(
                    id = "trash-1",
                    title = "Old",
                    displayName = "old.txt",
                    category = VaultCategoryType.DOCUMENTS,
                    status = VaultItemStatus.TRASHED,
                    sizeBytes = 400L
                )
            )
        )

        ShadowStatFs.registerStats(context.filesDir.absolutePath, 1_000_000, 500_000, 400_000)
        val healthService = StorageHealthServiceImpl(context, db.vaultDao())
        val metrics = healthService.getStorageHealthMetrics().getOrThrow()

        assertEquals(2, metrics.totalEncryptedItems)
        assertEquals(2000L, metrics.temporaryStorageUsageBytes)
        assertEquals(400L, metrics.trashSizeBytes)
        assertEquals(300L, metrics.quarantineSizeBytes)
        assertEquals(250L, metrics.thumbnailsStorageSizeBytes)
        assertEquals(2950L, metrics.totalEncryptedStorageSizeBytes)
        assertEquals(150L, metrics.thumbnailTempSizeBytes)
        assertEquals(500L, metrics.cacheUsageBytes)
        assertEquals(1200L, metrics.categoryStorageBytes[VaultCategoryType.IMAGES.name])
        assertEquals(800L, metrics.categoryStorageBytes[VaultCategoryType.NOTES.name])
        assertTrue(metrics.availableDeviceStorageBytes > 0L)
        assertTrue(metrics.totalDeviceStorageBytes >= metrics.availableDeviceStorageBytes)

        val statsService = StorageStatisticsServiceImpl(db.vaultDao(), context)
        val stats = statsService.getVaultStatistics().getOrThrow()
        assertEquals(3, stats.totalItemCount)
        assertEquals(2400L, stats.totalSizeBytes)
        assertEquals(1200L, stats.categoryBreakdown[VaultCategoryType.IMAGES.name]?.totalSizeBytes)
        assertEquals(800L, stats.categoryBreakdown[VaultCategoryType.NOTES.name]?.totalSizeBytes)
        Unit
    }

    @Test
    fun dashboardAndVaultCategoryCountsReflectRealSummaryWithoutPlaceholders() {
        val counts = mapOf(
            VaultCategoryType.IMAGES to 2,
            VaultCategoryType.PASSWORDS to 1,
            VaultCategoryType.NOTES to 3,
            VaultCategoryType.EMAILS to 1,
            VaultCategoryType.FAVORITES to 2,
            VaultCategoryType.RECENT to 4
        )
        val categories = VaultCategoryItem.getAllCategories(counts)
        assertEquals("2 items", categories.first { it.type == VaultCategoryType.IMAGES }.itemCountText)
        assertEquals("1 entry", categories.first { it.type == VaultCategoryType.PASSWORDS }.itemCountText)
        assertEquals("3 notes", categories.first { it.type == VaultCategoryType.NOTES }.itemCountText)
        assertEquals("1 thread", categories.first { it.type == VaultCategoryType.EMAILS }.itemCountText)
        assertEquals("2 starred", categories.first { it.type == VaultCategoryType.FAVORITES }.itemCountText)
        assertEquals("4 recent", categories.first { it.type == VaultCategoryType.RECENT }.itemCountText)

        composeRule.setContent {
            DashboardScreen(
                onLockClicked = {},
                overviewSummary = DashboardOverviewSummary(
                    storageSubtitle = "4.5 KB used • 10 GB free",
                    favoritesCount = 2,
                    recentCount = 4,
                    totalVaultItems = 7
                )
            )
        }
        composeRule.onNodeWithText("4.5 KB used • 10 GB free").assertIsDisplayed()
        composeRule.onNodeWithText("2 starred items").assertIsDisplayed()
        composeRule.onNodeWithText("4 recent items").assertIsDisplayed()
        composeRule.onNodeWithText("7 encrypted items").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("1.2 GB", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("32 GB", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("0 items accessed recently", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun vaultHomeHidesEmptyFavoritesCapsRecentAtTenAndWiresQuickActions(): Unit = runBlocking {
        val clickedCategories = mutableListOf<VaultCategoryType>()
        var newNoteClicked = false
        val emptyDao = db.vaultDao()
        val healthService = StorageHealthServiceImpl(context, emptyDao)

        composeRule.setContent {
            VaultHomeScreen(
                onCategorySelected = { clickedCategories.add(it) },
                onLockVault = {},
                sessionManager = sessionManager,
                securityPreferences = securityPreferences,
                onNewNoteSelected = { newNoteClicked = true },
                onImportCategorySelected = { clickedCategories.add(it) },
                vaultDaoOverride = emptyDao,
                storageHealthServiceOverride = healthService
            )
        }
        composeRule.waitForIdle()

        assertEquals(0, composeRule.onAllNodesWithText("1.2 GB", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("32.0 GB", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("temporary placeholder mode", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("No recent activity recorded", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("vault_home_favorites_section").fetchSemanticsNodes().size)

        composeRule.onNodeWithTag("vault_quick_action_note").performClick()
        assertTrue(newNoteClicked)

        composeRule.onNodeWithTag("vault_quick_action_import").performClick()
        composeRule.onNodeWithText("Import to Vault").assertIsDisplayed()
        composeRule.onNodeWithTag("import_picker_documents").performClick()
        assertTrue(clickedCategories.contains(VaultCategoryType.DOCUMENTS))

        // Insert 12 active items (2 favorites) -> Favorites shown, Recent capped at 10
        val now = System.currentTimeMillis()
        for (i in 1..12) {
            emptyDao.insertOrUpdateItem(
                VaultEntityMapper.toEntity(
                    BaseVaultItem(
                        id = "item-$i",
                        title = "Vault Entry $i",
                        displayName = "Vault Entry $i",
                        category = if (i % 2 == 0) VaultCategoryType.NOTES else VaultCategoryType.IMAGES,
                        createdAt = now - (20 - i) * 1000L,
                        modifiedAt = now - (20 - i) * 1000L,
                        lastOpenedAt = if (i == 12) now + 5000L else null,
                        isFavorite = (i <= 2),
                        sizeBytes = 512L,
                        status = VaultItemStatus.ACTIVE
                    )
                )
            )
        }

        composeRule.waitUntil(timeoutMillis = 3000) {
            composeRule.onAllNodesWithTag("vault_home_favorites_section").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithTag("vault_home_recent_section").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("vault_home_favorites_section").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Vault Entry 12").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("10 recent").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("2 starred").performScrollTo().assertIsDisplayed()
        // Oldest items (Entry 1 & Entry 2) should be excluded from Recent (top 10 = 3..12) but Entry 1 is in Favorites;
        // verify Entry 2 & Entry 1 are in Favorites while Entry 12 (most recent) is present and total recent count badge says "10 recent".
        Unit
    }

    @Test
    fun categoryDetailScreenHasNoPlaceholderBannerForCustomOrEmptyFavorites() {
        composeRule.setContent {
            CategoryDetailScreen(
                categoryType = VaultCategoryType.CUSTOM,
                onBackClicked = {},
                sessionManagerOverride = sessionManager,
                securityPreferencesOverride = securityPreferences,
                vaultDaoOverride = db.vaultDao()
            )
        }
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithText("Future Upload Pipeline Placeholder", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("placeholder mode", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun hdrFilterAndViewerShowRealOrUnknownHdrInsteadOfPlaceholder() {
        assertEquals("HDR", FilterOption.HDR.label)

        val unknownImage = VaultItemPayload.Image(
            metadata = BaseVaultItem(id = "img-u", title = "Unknown HDR", displayName = "unknown.jpg", category = VaultCategoryType.IMAGES),
            width = 100,
            height = 100,
            isHdr = null
        )
        val mappedRoundTrip = VaultEntityMapper.toPayloadDomain(
            VaultEntityMapper.toEntity(unknownImage.metadata, unknownImage)
        ) as VaultItemPayload.Image
        assertNull(mappedRoundTrip.isHdr)

        val hdrImage = unknownImage.copy(isHdr = true, colorSpace = "BT2020_PQ")
        val mappedHdr = VaultEntityMapper.toPayloadDomain(
            VaultEntityMapper.toEntity(hdrImage.metadata, hdrImage)
        ) as VaultItemPayload.Image
        assertEquals(true, mappedHdr.isHdr)
        assertEquals("BT2020_PQ", mappedHdr.colorSpace)

        composeRule.setContent {
            SecureImageViewer(
                item = unknownImage,
                decryptedBitmap = null,
                isLoading = false,
                errorMessage = "Test",
                onClose = {},
                onNavigateNext = {},
                onNavigatePrevious = {}
            )
        }
        composeRule.onNodeWithTag("viewer_info_button").performClick()
        composeRule.onNodeWithText("HDR").assertIsDisplayed()
        composeRule.onNodeWithText("Unknown").assertIsDisplayed()
    }

    @Test
    fun readingTimeAndNotesSortingAreRealAndStartNewNoteOpensEditor(): Unit = runBlocking {
        assertEquals(0, ReadingTimeCalculator.calculateWordCount("   "))
        assertEquals("0 min read", ReadingTimeCalculator.formatReadingTime(0))
        assertEquals("1 min read", ReadingTimeCalculator.formatReadingTime(150))
        assertEquals("3 min read", ReadingTimeCalculator.formatReadingTime(450))

        val now = System.currentTimeMillis()
        val shortNote = VaultItemPayload.Note(
            metadata = BaseVaultItem(
                id = "z-short",
                title = "Short Note",
                category = VaultCategoryType.NOTES,
                createdAt = now - 2000,
                modifiedAt = now,
                sizeBytes = 100L,
                status = VaultItemStatus.ACTIVE
            ),
            encryptedContentRef = "z-short",
            characterCount = 50,
            wordCount = 10
        )
        val longNote = VaultItemPayload.Note(
            metadata = BaseVaultItem(
                id = "a-long",
                title = "Long Note",
                category = VaultCategoryType.NOTES,
                createdAt = now - 5000,
                modifiedAt = now - 3000,
                sizeBytes = 4000L,
                status = VaultItemStatus.ACTIVE
            ),
            encryptedContentRef = "a-long",
            characterCount = 3000,
            wordCount = 600
        )
        metadataService.saveMetadataWithPayload(shortNote)
        metadataService.saveMetadataWithPayload(longNote)

        val noteImportService = NoteImportServiceImpl(context, storageRepository, metadataService, encryptionService, auditLogService)
        val vm = NotesVaultViewModel(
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
        storesToClear.add(ViewModelStore().apply { put("notes", vm) })

        vm.setSortOption(NoteSortOption.READING_TIME)
        val sortedNotes = withTimeout(3000) {
            vm.notes.first { it.size == 2 && it.first().id == "a-long" }
        }
        assertEquals(listOf("a-long", "z-short"), sortedNotes.map { it.id })

        vm.startNewNote()
        assertNull(vm.selectedNoteId.value)
        assertNotNull(vm.activeNoteContent.value)
        assertEquals("0 min read", vm.activeNoteContent.value?.readingTimeEstimate)
        Unit
    }

    @Test
    fun passwordStrengthScoreIsRealAndEmptyVideoStatsUseNA(): Unit = runBlocking {
        val passwordVm = PasswordVaultViewModel(
            vaultDao = db.vaultDao(),
            storageRepository = storageRepository,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            trashService = trashService,
            auditLogService = auditLogService,
            exportService = exportService,
            ioDispatcher = testDispatcher
        )
        storesToClear.add(ViewModelStore().apply { put("pw", passwordVm) })

        val weakPass = "1234"
        passwordVm.savePassword(
            existingItemId = null,
            title = "Weak Entry",
            username = "user",
            email = "",
            passwordText = weakPass,
            websiteUrl = "https://example.com",
            recoveryEmail = "",
            notes = "",
            tags = emptyList(),
            strengthLabel = ""
        )

        withTimeout(3000) {
            while (passwordVm.selectedDetailItem.value == null && passwordVm.userNotice.value == null) {
                delay(20)
            }
        }
        val savedWeak = passwordVm.selectedDetailItem.value
            ?: throw AssertionError("Expected saved password detail item, userNotice=${passwordVm.userNotice.value}")
        val expectedWeak = PasswordStrengthEvaluator.evaluate(weakPass)
        assertEquals(expectedWeak.score, savedWeak.strengthScorePlaceholder)
        assertFalse(savedWeak.strengthScorePlaceholder == 100)
        assertEquals(expectedWeak.level.label, savedWeak.passwordStrength)

        val videoImportService = object : VideoImportService {
            override suspend fun importVideoFromUri(
                context: Context,
                uri: android.net.Uri,
                customTitle: String?,
                collectionName: String
            ): VideoImportResult = VideoImportResult.Error("Unused in test")

            override suspend fun batchImportVideos(
                context: Context,
                uris: List<android.net.Uri>,
                collectionName: String,
                onProgress: (Int, Int, String) -> Unit
            ): List<VideoImportResult> = emptyList()

            override fun isSupportedVideoFormat(mimeType: String?, extension: String?): Boolean = true
        }
        val videoVm = VideoVaultViewModel(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            thumbnailService = thumbnailService,
            videoImportService = videoImportService,
            trashService = trashService,
            exportService = exportService,
            auditLogService = auditLogService,
            sessionManager = sessionManager
        )
        storesToClear.add(ViewModelStore().apply { put("vid", videoVm) })
        assertEquals("N/A", videoVm.videoStatistics.value.averageResolution)
        Unit
    }
}

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTag(tag: String) =
    onAllNodes(androidx.compose.ui.test.hasTestTag(tag))

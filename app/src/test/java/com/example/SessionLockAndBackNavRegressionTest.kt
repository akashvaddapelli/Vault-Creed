package com.example

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.StorageError
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.data.vault.note.NoteImportServiceImpl
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportService
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.SessionManager
import com.example.security.TotpManager
import com.example.security.ProtectedNavigationGuard
import com.example.security.runVaultIdleTimeoutLoop
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.vault.CategoryDetailScreen
import com.example.ui.vault.VaultHomeScreen
import com.example.ui.vault.VaultPinViewModel
import com.example.ui.vault.image.ImageGalleryViewModel
import com.example.ui.vault.image.ImageGalleryScreen
import com.example.ui.vault.note.NotesVaultViewModel
import com.example.ui.vault.note.SecureNoteEditor
import com.example.ui.vault.video.VideoVaultViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SessionLockAndBackNavRegressionTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var vaultRoot: File
    private var fakeClockMs = 1_700_000_000_000L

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

    private class ControllableFakeEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x5A }, "AES")
    ) : EncryptionService {
        var decryptEnteredBarrier: CompletableDeferred<Unit>? = null
        var decryptReleaseBarrier: CompletableDeferred<Unit>? = null

        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> {
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                val ciphertext = cipher.doFinal(plaintext)
                val packed = ByteArray(12 + ciphertext.size)
                System.arraycopy(iv, 0, packed, 0, 12)
                System.arraycopy(ciphertext, 0, packed, 12, ciphertext.size)
                Result.success(packed)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> {
            decryptEnteredBarrier?.complete(Unit)
            decryptReleaseBarrier?.await()
            return try {
                if (ciphertext.size < 12) {
                    return Result.failure(StorageError.CorruptedData("Ciphertext too short"))
                }
                val iv = ByteArray(12)
                System.arraycopy(ciphertext, 0, iv, 0, 12)
                val cipherOnly = ByteArray(ciphertext.size - 12)
                System.arraycopy(ciphertext, 12, cipherOnly, 0, cipherOnly.size)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                Result.success(cipher.doFinal(cipherOnly))
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Decryption failure", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private fun createInMemorySecurityPreferences(sessionTimeoutSeconds: Int = 300): SecurityPreferences {
        val aesKey = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
        val prefs = SecurityPreferences(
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
        prefs.isOnboardingCompleted = true
        prefs.sessionTimeoutSeconds = sessionTimeoutSeconds
        prefs.autoLockTimeoutSeconds = 60
        val totpSecret = TotpManager.generateSecretKey()
        prefs.totpSecret = totpSecret
        prefs.isTotpVerified = true
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin("123456", salt)
        return prefs
    }

    private fun resetVaultDatabaseSingleton() {
        val field = VaultDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val existing = field.get(null) as? VaultDatabase
        if (existing != null && existing.isOpen) {
            existing.close()
        }
        field.set(null, null)
    }

    private var installedTestKeyStoreProvider = false

    class TestInMemoryAndroidKeyStoreSpi : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String?) = Unit
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineContainsAlias(alias: String?): Boolean = false
        override fun engineSize(): Int = 0
        override fun engineIsKeyEntry(alias: String?): Boolean = false
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    @Suppress("DEPRECATION")
    private class TestAndroidKeyStoreProvider : Provider("AndroidKeyStore", 1.0, "Robolectric test KeyStore provider") {
        init {
            put("KeyStore.AndroidKeyStore", TestInMemoryAndroidKeyStoreSpi::class.java.name)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        if (Security.getProvider("AndroidKeyStore") == null) {
            Security.addProvider(TestAndroidKeyStoreProvider())
            installedTestKeyStoreProvider = true
        }
        context = ApplicationProvider.getApplicationContext()
        fakeClockMs = 1_700_000_000_000L
        vaultRoot = File(context.filesDir, "vault")
        vaultRoot.deleteRecursively()
        resetVaultDatabaseSingleton()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            db.close()
        }
        resetVaultDatabaseSingleton()
        vaultRoot.deleteRecursively()
        if (installedTestKeyStoreProvider) {
            Security.removeProvider("AndroidKeyStore")
            installedTestKeyStoreProvider = false
        }
        Dispatchers.resetMain()
    }

    private suspend fun waitUntil(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            delay(20)
        }
    }

    // --- FIX 2a: Idle loop re-arms when remaining time grows and locks when expired ---

    @Test
    fun `runVaultIdleTimeoutLoop re-arms when user interaction extends session and locks after true idle`() = runBlocking {
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val recordedDelays = mutableListOf<Long>()
        var timedOutCount = 0

        runVaultIdleTimeoutLoop(
            sessionManager = sessionManager,
            sessionTimeoutSecondsProvider = { 10 },
            onTimedOut = { timedOutCount++ },
            delayMillis = { waitMs ->
                recordedDelays.add(waitMs)
                if (recordedDelays.size == 1) {
                    // Simulate 7s elapsed, then real user interaction extending timeout back to 10s
                    fakeClockMs += 7_000L
                    assertTrue(sessionManager.refreshVaultSessionActivity(10))
                } else {
                    // Simulate full 10s idle with no interaction
                    fakeClockMs += waitMs
                }
            }
        )

        assertEquals(listOf(10_000L, 10_000L), recordedDelays)
        assertEquals(1, timedOutCount)
        assertFalse(sessionManager.hasValidVaultSession(10))
    }

    // --- FIX 2b: Pointer interaction refreshes VaultHome & CategoryDetail, never resurrects expired session ---

    @Test
    fun `VaultHomeScreen real touch refreshes active vault session and does not refresh expired session`() {
        val prefs = createInMemorySecurityPreferences(sessionTimeoutSeconds = 10)
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        composeTestRule.setContent {
            VaultHomeScreen(
                onCategorySelected = {},
                onLockVault = {},
                sessionManager = sessionManager,
                securityPreferences = prefs
            )
        }

        // Idle for 6 seconds without interaction -> remaining is 4s
        fakeClockMs += 6_000L
        assertEquals(4_000L, sessionManager.remainingVaultSessionMillis(10))

        // Real pointer press on VaultHomeScreen refreshes remaining back to full 10s
        composeTestRule.onNodeWithText("Encrypted Vault").performTouchInput {
            click()
        }
        composeTestRule.waitForIdle()
        assertEquals(10_000L, sessionManager.remainingVaultSessionMillis(10))

        // Advance past expiry (11s idle) -> expired session must NOT refresh on touch
        fakeClockMs += 11_000L
        composeTestRule.onNodeWithText("Encrypted Vault").performTouchInput {
            click()
        }
        composeTestRule.waitForIdle()
        assertFalse(sessionManager.hasValidVaultSession(10))
        assertFalse(sessionManager.isVaultSessionActive.value)
    }

    @Test
    fun `CategoryDetailScreen real touch refreshes active session and locks on expiry`() {
        val prefs = createInMemorySecurityPreferences(sessionTimeoutSeconds = 10)
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
        var authRequiredCount = 0

        composeTestRule.setContent {
            CategoryDetailScreen(
                categoryType = VaultCategoryType.NOTES,
                onBackClicked = {},
                onAuthRequired = { authRequiredCount++ },
                sessionManagerOverride = sessionManager,
                securityPreferencesOverride = prefs
            )
        }

        fakeClockMs += 5_000L
        assertEquals(5_000L, sessionManager.remainingVaultSessionMillis(10))

        // Real tap on protected category content refreshes idle window back to 10s
        composeTestRule.onNodeWithText("Notes Session").performTouchInput {
            click()
        }
        composeTestRule.waitForIdle()
        assertEquals(10_000L, sessionManager.remainingVaultSessionMillis(10))
        assertEquals(0, authRequiredCount)

        // Advance past timeout without user interaction, then trigger state validation
        fakeClockMs += 10_001L
        assertFalse(sessionManager.hasValidVaultSession(10))
        composeTestRule.waitUntil(timeoutMillis = 3000L) { authRequiredCount >= 1 }
        assertTrue(authRequiredCount >= 1)
    }

    // --- FIX 2c: NotesVaultViewModel & VideoVaultViewModel clear sensitive state on lock ---

    @Test
    fun `NotesVaultViewModel wipes decrypted note state on vault lock and drops stale in-flight decryptions`() = runBlocking {
        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()
        val storageService = StorageServiceImpl(context)
        val encryption = ControllableFakeEncryptionService()
        val metadataService = MetadataServiceImpl(vaultDao)
        val integrityService = IntegrityServiceImpl(storageService, metadataService, encryption)
        val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(auditDao)
        val exportService = ExportServiceImpl(context, storageService, encryption, metadataService)
        val storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )
        val noteImportService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryption,
            auditLogService = auditLogService
        )
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val savedNote = noteImportService.createNote(
            title = "Synthetic Note",
            contentPayload = NoteContentPayload(
                markdownContent = "Top secret synthetic note body",
                plainTextContent = "Top secret synthetic note body",
                wordCount = 5,
                readingTimeEstimate = "1 min read"
            ),
            isFavorite = false,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()

        val viewModel = NotesVaultViewModel(
            noteImportService = noteImportService,
            storageRepository = storageRepository,
            vaultDao = vaultDao,
            metadataService = metadataService,
            storageService = storageService,
            trashService = trashService,
            exportService = exportService,
            encryptionService = encryption,
            integrityService = integrityService,
            auditLogService = auditLogService,
            sessionManager = sessionManager
        )

        // 1. Open note -> lock vault -> decrypted note content must wipe immediately
        viewModel.selectNote(savedNote.id)
        waitUntil { viewModel.activeNoteContent.value != null }
        assertEquals("Top secret synthetic note body", viewModel.activeNoteContent.value?.markdownContent)

        sessionManager.lockVaultSessionNow()
        waitUntil { viewModel.selectedNoteId.value == null && viewModel.activeNoteContent.value == null }
        assertNull(viewModel.selectedNoteId.value)
        assertNull(viewModel.activeNoteContent.value)

        // 2. While locked, selectNote must refuse to open
        viewModel.selectNote(savedNote.id)
        assertNull(viewModel.selectedNoteId.value)
        assertNull(viewModel.activeNoteContent.value)

        // 3. Stale in-flight decryption completing after lock+re-unlock must be discarded
        sessionManager.startVaultSession()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        encryption.decryptEnteredBarrier = entered
        encryption.decryptReleaseBarrier = release

        viewModel.selectNote(savedNote.id)
        entered.await()
        // Rotate vault session ID while decrypt is paused
        sessionManager.lockVaultSessionNow()
        sessionManager.startVaultSession()
        release.complete(Unit)

        delay(120)
        assertNull("Stale decryption across session ID rotation must be discarded", viewModel.activeNoteContent.value)
    }

    @Test
    fun `VideoVaultViewModel stops active player cleanup callback on lock and refuses open while locked`() = runBlocking {
        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()
        val storageService = StorageServiceImpl(context)
        val encryption = ControllableFakeEncryptionService()
        val metadataService = MetadataServiceImpl(vaultDao)
        val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(auditDao)
        val exportService = ExportServiceImpl(context, storageService, encryption, metadataService)
        val thumbnailService = ThumbnailServiceImpl(context, encryption)
        val noOpVideoImportService = object : VideoImportService {
            override suspend fun importVideoFromUri(
                context: Context,
                uri: Uri,
                customTitle: String?,
                collectionName: String
            ): VideoImportResult = VideoImportResult.Error("unused")

            override suspend fun batchImportVideos(
                context: Context,
                uris: List<Uri>,
                collectionName: String,
                onProgress: (processed: Int, total: Int, currentName: String) -> Unit
            ): List<VideoImportResult> = emptyList()

            override fun isSupportedVideoFormat(mimeType: String?, extension: String?): Boolean = false
        }
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        val viewModel = VideoVaultViewModel(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryption,
            thumbnailService = thumbnailService,
            videoImportService = noOpVideoImportService,
            trashService = trashService,
            exportService = exportService,
            auditLogService = auditLogService,
            sessionManager = sessionManager
        )

        val videoPayload = VaultItemPayload.Video(
            metadata = BaseVaultItem(
                id = UUID.randomUUID().toString(),
                title = "synthetic_clip.mp4",
                category = VaultCategoryType.VIDEOS,
                status = VaultItemStatus.ACTIVE,
                sizeBytes = 2048L
            ),
            mimeType = "video/mp4",
            durationMs = 5000L
        )

        val cleanupCalls = AtomicInteger(0)
        viewModel.openVideoPlayer(videoPayload)
        assertNotNull(viewModel.activePlayingItem.value)
        viewModel.registerActivePlayerCleanup { cleanupCalls.incrementAndGet() }

        // Lock vault session -> active player cleared & release callback triggered
        sessionManager.lockVaultSessionNow()
        waitUntil { viewModel.activePlayingItem.value == null && cleanupCalls.get() == 1 }
        assertNull(viewModel.activePlayingItem.value)
        assertEquals(1, cleanupCalls.get())

        // Opening while locked must fail closed
        viewModel.openVideoPlayer(videoPayload)
        assertNull(viewModel.activePlayingItem.value)
    }

    // --- FIX 3 (B9): BackHandler routing in MainActivityContent and inner viewers/modes ---

    @Test
    fun `ProtectedNavigationGuard correctly resolves navigation screens based on session states`() {
        val sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }

        // Before app session
        assertEquals(AppScreen.DIAGNOSTIC, ProtectedNavigationGuard.resolveScreen(AppScreen.DASHBOARD, sessionManager, 300))
        assertEquals(AppScreen.DIAGNOSTIC, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 300))

        // After app session, before vault session
        sessionManager.startApplicationSession()
        assertEquals(AppScreen.DASHBOARD, ProtectedNavigationGuard.resolveScreen(AppScreen.DASHBOARD, sessionManager, 300))
        assertEquals(AppScreen.VAULT_PIN, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 300))

        // After vault session
        sessionManager.startVaultSession()
        assertEquals(AppScreen.VAULT_HOME, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_HOME, sessionManager, 300))
        assertEquals(AppScreen.VAULT_CATEGORY, ProtectedNavigationGuard.resolveScreen(AppScreen.VAULT_CATEGORY, sessionManager, 300))
    }

    @Test
    fun `inner BackHandlers dismiss SecureNoteEditor and ImageGalleryScreen inline search without leaving screen`() {
        var editorBackCalls = 0
        var galleryBackCalls = 0
        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()
        val storageService = StorageServiceImpl(context)
        val encryption = ControllableFakeEncryptionService()
        val metadataService = MetadataServiceImpl(vaultDao)
        val integrityService = IntegrityServiceImpl(storageService, metadataService, encryption)
        val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(auditDao)
        val exportService = ExportServiceImpl(context, storageService, encryption, metadataService)
        val storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )
        val thumbnailService = ThumbnailServiceImpl(context, encryption)
        val imageImportService = ImageImportServiceImpl(
            context = context,
            encryptionService = encryption,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = vaultDao,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService
        )
        val imageGalleryViewModel = ImageGalleryViewModel(
            imageImportService = imageImportService,
            storageRepository = storageRepository,
            metadataService = metadataService,
            trashService = trashService,
            exportService = exportService,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            integrityService = integrityService,
            sessionManager = SessionManager(SessionStorageServiceImpl()) { fakeClockMs }.apply {
                startApplicationSession()
                startVaultSession()
            }
        )

        var showEditor by mutableStateOf(true)
        composeTestRule.setContent {
            if (showEditor) {
                SecureNoteEditor(
                    noteTitle = "Draft Title",
                    contentPayload = NoteContentPayload(
                        markdownContent = "Body",
                        plainTextContent = "Body",
                        wordCount = 1,
                        readingTimeEstimate = "1 min read"
                    ),
                    onSave = { _, _, _, _, _, _, _ -> },
                    onRestoreVersion = {},
                    onBack = { editorBackCalls++ }
                )
            } else {
                ImageGalleryScreen(
                    viewModel = imageGalleryViewModel,
                    onBackClicked = { galleryBackCalls++ }
                )
            }
        }

        // Back on SecureNoteEditor calls onBack instead of bubbling out
        composeTestRule.runOnUiThread { composeTestRule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, editorBackCalls)

        // Switch to ImageGalleryScreen, open inline search, press Back -> closes search only, does NOT leave screen
        composeTestRule.runOnUiThread { showEditor = false }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("gallery_search_toggle").performClick()
        composeTestRule.onNodeWithTag("gallery_search_input").assertIsDisplayed()

        composeTestRule.runOnUiThread { composeTestRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeTestRule.waitForIdle()
        assertEquals(0, galleryBackCalls)
    }
}

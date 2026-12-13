package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.DocumentType
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.StorageError
import com.example.data.vault.document.DocumentImportServiceImpl
import com.example.security.SessionManager
import com.example.ui.vault.document.DocumentPreviewTempManager
import com.example.ui.vault.document.DocumentVaultViewModel
import com.example.ui.vault.document.SecureDocumentViewer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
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
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DocumentPreviewTempCleanupTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var storageService: StorageServiceImpl
    private lateinit var fakeEncryption: ControllableFakeEncryptionService
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var documentImportService: DocumentImportServiceImpl
    private lateinit var sessionManager: SessionManager
    private lateinit var viewModel: DocumentVaultViewModel
    private lateinit var vaultRoot: File
    private lateinit var previewDir: File
    private lateinit var exportsDir: File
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

    private class ControllableFakeEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x33 }, "AES")
    ) : EncryptionService {
        var decryptEnteredBarrier: CompletableDeferred<Unit>? = null
        var decryptReleaseBarrier: CompletableDeferred<Unit>? = null
        var decryptPostComputeWait: Boolean = false
        var onBeforeReleaseHook: (() -> Unit)? = null
        @Volatile
        var lastDecryptedArray: ByteArray? = null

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
            if (!decryptPostComputeWait) {
                decryptEnteredBarrier?.complete(Unit)
                decryptReleaseBarrier?.await()
            }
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
                val plain = cipher.doFinal(cipherOnly)
                lastDecryptedArray = plain
                if (decryptPostComputeWait) {
                    onBeforeReleaseHook?.invoke()
                }
                Result.success(plain)
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Decryption failure", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        if (Security.getProvider("AndroidKeyStore") == null) {
            Security.addProvider(TestAndroidKeyStoreProvider())
            installedTestKeyStoreProvider = true
        }
        context = ApplicationProvider.getApplicationContext()
        vaultRoot = File(context.filesDir, "vault")
        vaultRoot.deleteRecursively()
        previewDir = DocumentPreviewTempManager.getPreviewTempDir(context)
        previewDir.deleteRecursively()
        exportsDir = File(context.cacheDir, "vault_exports")
        exportsDir.deleteRecursively()

        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()

        storageService = StorageServiceImpl(context)
        fakeEncryption = ControllableFakeEncryptionService()
        metadataService = MetadataServiceImpl(vaultDao)
        integrityService = IntegrityServiceImpl(storageService, metadataService, fakeEncryption)
        trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        auditLogService = AuditLogServiceImpl(auditDao)
        exportService = ExportServiceImpl(context, storageService, fakeEncryption, metadataService)

        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = fakeEncryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )

        documentImportService = DocumentImportServiceImpl(
            context = context,
            encryptionService = fakeEncryption,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = vaultDao,
            auditLogService = auditLogService,
            thumbnailService = ThumbnailServiceImpl(context, fakeEncryption)
        )

        sessionManager = SessionManager(SessionStorageServiceImpl())
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()

        viewModel = DocumentVaultViewModel(
            documentImportService = documentImportService,
            storageRepository = storageRepository,
            vaultDao = vaultDao,
            metadataService = metadataService,
            storageService = storageService,
            trashService = trashService,
            exportService = exportService,
            encryptionService = fakeEncryption,
            integrityService = integrityService,
            auditLogService = auditLogService,
            sessionManager = sessionManager,
            previewTempCacheDir = context.cacheDir
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            db.close()
        }
        vaultRoot.deleteRecursively()
        previewDir.deleteRecursively()
        exportsDir.deleteRecursively()
        File(context.cacheDir, "unrelated_cache.txt").delete()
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
                throw AssertionError("Condition was not met within ${timeoutMs}ms")
            }
            delay(20)
        }
    }

    private suspend fun saveEncryptedDocument(
        title: String,
        docType: DocumentType,
        rawBytes: ByteArray
    ): VaultItemPayload.Document {
        val id = UUID.randomUUID().toString()
        val ext = when (docType) {
            DocumentType.PDF -> "pdf"
            DocumentType.APK -> "apk"
            else -> "txt"
        }
        val mime = when (docType) {
            DocumentType.PDF -> "application/pdf"
            DocumentType.APK -> "application/vnd.android.package-archive"
            else -> "text/plain"
        }
        val meta = BaseVaultItem(
            id = id,
            title = title,
            displayName = "$title.$ext",
            category = VaultCategoryType.DOCUMENTS,
            status = VaultItemStatus.ACTIVE,
            sizeBytes = rawBytes.size.toLong()
        )
        val payload = VaultItemPayload.Document(
            metadata = meta,
            mimeType = mime,
            extension = ext,
            documentType = docType
        )
        val saveResult = storageRepository.saveItem(payload, rawBytes)
        assertTrue("Document save failed", saveResult.isSuccess)
        return payload
    }

    @Test
    fun `preview temp file isolated in dedicated dir and cleaned on completion without touching exports`() {
        exportsDir.mkdirs()
        val userExportFile = File(exportsDir, "user_requested_export.pdf").apply {
            writeText("USER_EXPORT_DATA")
        }
        val unrelatedCacheFile = File(context.cacheDir, "unrelated_cache.txt").apply {
            writeText("UNRELATED_CACHE")
        }

        val tempFile = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf")
        assertEquals(DocumentPreviewTempManager.PREVIEW_TEMP_DIR_NAME, tempFile.parentFile?.name)
        assertTrue(tempFile.name.startsWith("preview_pdf_"))
        DocumentPreviewTempManager.writePreviewBytes(tempFile, "PLAINTEXT_PDF_BYTES".toByteArray())
        assertTrue(tempFile.exists())

        DocumentPreviewTempManager.cleanupTempFile(tempFile)
        assertFalse("Preview temp file must be deleted", tempFile.exists())
        assertTrue("User export file must be preserved", userExportFile.exists())
        assertEquals("USER_EXPORT_DATA", userExportFile.readText())
        assertTrue("Unrelated cache file must be preserved", unrelatedCacheFile.exists())
    }

    @Test
    fun `failed write or parse failure cleans up preview temp file and preserves exports`() {
        exportsDir.mkdirs()
        val userExportFile = File(exportsDir, "safe_export.apk").apply {
            writeText("EXPORTED_APK")
        }

        var tempFile: File? = null
        var caughtFailure = false
        try {
            tempFile = DocumentPreviewTempManager.createPreviewTempFile(context, "apk", ".apk")
            DocumentPreviewTempManager.writePreviewBytes(tempFile, "PARTIAL_SENSITIVE_BYTES".toByteArray())
            assertTrue(tempFile.exists())
            throw IllegalStateException("Simulated parser or write failure")
        } catch (_: IllegalStateException) {
            caughtFailure = true
        } finally {
            DocumentPreviewTempManager.cleanupTempFile(tempFile)
        }

        assertTrue(caughtFailure)
        assertNotNull(tempFile)
        assertFalse("Temp file must be wiped and deleted even after failure", tempFile!!.exists())
        assertTrue("User export must remain untouched", userExportFile.exists())
        assertEquals("EXPORTED_APK", userExportFile.readText())
    }

    @Test
    fun `closeDocumentViewer purges preview temp files and wipes decrypted bytes while preserving exports`() = runBlocking {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_doc.pdf").apply { writeText("KEEP_EXPORT") }

        val payload = saveEncryptedDocument("contract", DocumentType.TXT, "CONFIDENTIAL_DOC".toByteArray())
        viewModel.openDocumentViewer(payload)
        waitUntil { viewModel.decryptedBytesState.value != null }

        val decryptedRef = viewModel.decryptedBytesState.value!!
        val lingeringTemp = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf")
        DocumentPreviewTempManager.writePreviewBytes(lingeringTemp, "TEMP_PDF".toByteArray())
        assertTrue(lingeringTemp.exists())

        viewModel.closeDocumentViewer()

        assertNull(viewModel.activeViewingItem.value)
        assertNull(viewModel.decryptedBytesState.value)
        assertTrue("Decrypted buffer must be zeroed", decryptedRef.all { it == 0.toByte() })
        assertFalse("Preview temp file must be purged on viewer close", lingeringTemp.exists())
        assertTrue("User export must be preserved", userExport.exists())
    }

    @Test
    fun `vault lock cancels suspended in-flight decrypt and purges preview temp files`() = runBlocking {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_export.pdf").apply { writeText("EXPORT_INTACT") }

        val payload = saveEncryptedDocument("secret_pdf", DocumentType.PDF, "SECRET_PDF_PAYLOAD".toByteArray())

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fakeEncryption.decryptEnteredBarrier = entered
        fakeEncryption.decryptReleaseBarrier = release

        viewModel.openDocumentViewer(payload)
        entered.await()

        val stalePreviewTemp = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf")
        DocumentPreviewTempManager.writePreviewBytes(stalePreviewTemp, "PARTIAL_PREVIEW".toByteArray())
        assertTrue(stalePreviewTemp.exists())

        // Lock vault session while decrypt is suspended -> triggers closeDocumentViewer + job cancellation
        sessionManager.lockVaultSessionNow()
        release.complete(Unit)
        delay(100)

        assertNull("Active item must remain cleared on lock", viewModel.activeViewingItem.value)
        assertNull("Cancelled decrypt must not populate viewer state", viewModel.decryptedBytesState.value)
        assertFalse("Preview temp file must be purged on lock", stalePreviewTemp.exists())
        assertTrue("User export must be preserved", userExport.exists())
    }

    @Test
    fun `session ID change during decrypt disposes late buffer zeroes bytes and purges temp`() = runBlocking {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_export_late.pdf").apply { writeText("EXPORT_INTACT_LATE") }

        val payload = saveEncryptedDocument("late_pdf", DocumentType.PDF, "LATE_SECRET_PAYLOAD".toByteArray())

        val stalePreviewTemp = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf")
        DocumentPreviewTempManager.writePreviewBytes(stalePreviewTemp, "LATE_TEMP".toByteArray())
        assertTrue(stalePreviewTemp.exists())

        // Simulate decrypt finishing right as vault session ID rotated (lock + immediate re-unlock)
        fakeEncryption.decryptPostComputeWait = true
        fakeEncryption.onBeforeReleaseHook = {
            sessionManager.lockVaultSessionNow()
            sessionManager.startVaultSession()
        }

        viewModel.openDocumentViewer(payload)
        delay(150)

        assertNull("Late decrypt result must be discarded when session ID changes", viewModel.decryptedBytesState.value)
        val lateBuffer = fakeEncryption.lastDecryptedArray
        assertNotNull("Decrypt should have produced a buffer before post-check", lateBuffer)
        assertTrue("Late decrypted byte buffer must be zeroed before disposal", lateBuffer!!.all { it == 0.toByte() })
        assertFalse("Preview temp file must be purged when late result is disposed", stalePreviewTemp.exists())
        assertTrue("User export must be preserved", userExport.exists())
    }

    @Test
    fun `openDocumentViewer refuses decrypt when vault session is locked`() = runBlocking {
        val payload = saveEncryptedDocument("locked_doc", DocumentType.TXT, "SHOULD_NOT_DECRYPT".toByteArray())
        sessionManager.lockVaultSessionNow()

        viewModel.openDocumentViewer(payload)
        delay(50)

        assertNull(viewModel.activeViewingItem.value)
        assertNull(viewModel.decryptedBytesState.value)
        assertEquals("Vault session is locked or inactive.", viewModel.viewerError.value)
    }

    @Test
    fun `SecureDocumentViewer UI dismiss purges preview temp files and wipes decrypted bytes`() {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "exported.txt").apply { writeText("DO_NOT_DELETE") }

        val plainBytes = "PLAINTEXT_CONTENT".toByteArray()
        val payload = VaultItemPayload.Document(
            metadata = BaseVaultItem(
                id = "doc-ui-1",
                title = "readme",
                displayName = "readme.txt",
                category = VaultCategoryType.DOCUMENTS,
                status = VaultItemStatus.ACTIVE,
                sizeBytes = plainBytes.size.toLong()
            ),
            mimeType = "text/plain",
            extension = "txt",
            documentType = DocumentType.TXT
        )

        val previewTemp = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf")
        DocumentPreviewTempManager.writePreviewBytes(previewTemp, "TEMP_PREVIEW_CONTENT".toByteArray())
        assertTrue(previewTemp.exists())

        var showViewer by mutableStateOf(true)
        composeTestRule.setContent {
            if (showViewer) {
                SecureDocumentViewer(
                    payload = payload,
                    decryptedBytes = plainBytes,
                    onClose = { showViewer = false }
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("close_document_viewer_button").performClick()
        composeTestRule.waitForIdle()

        assertFalse("Viewer should be dismissed", showViewer)
        assertTrue("Decrypted bytes must be zeroed on dispose", plainBytes.all { it == 0.toByte() })
        assertFalse("Preview temp file must be purged on viewer dismiss", previewTemp.exists())
        assertTrue("User export must remain untouched", userExport.exists())
    }

    @Test
    fun `MainActivity startup purges orphaned preview temp files from prior crash while preserving exports`() {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_saved_export.pdf").apply {
            writeText("USER_EXPORT_BYTES")
        }
        val unrelatedCache = File(context.cacheDir, "unrelated_cache.txt").apply {
            writeText("OTHER_CACHE")
        }

        val orphanPdf = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf").apply {
            DocumentPreviewTempManager.writePreviewBytes(this, "ORPHAN_PDF_PLAINTEXT".toByteArray())
        }
        val orphanApk = DocumentPreviewTempManager.createPreviewTempFile(context, "apk", ".apk").apply {
            DocumentPreviewTempManager.writePreviewBytes(this, "ORPHAN_APK_PLAINTEXT".toByteArray())
        }
        assertTrue(orphanPdf.exists())
        assertTrue(orphanApk.exists())

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertFalse("Orphaned PDF preview file must be purged on restart", orphanPdf.exists())
                assertFalse("Orphaned APK preview file must be purged on restart", orphanApk.exists())
                assertTrue("User export file must be preserved across startup cleanup", userExport.exists())
                assertEquals("USER_EXPORT_BYTES", userExport.readText())
                assertTrue("Unrelated cache file must be preserved", unrelatedCache.exists())
            }
            scenario.moveToState(Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun `MainActivity ON_STOP backgrounding purges active preview temp files while preserving exports`() {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "background_export.pdf").apply {
            writeText("KEEP_ON_BACKGROUND")
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var activePreviewTemp: File
            scenario.onActivity {
                activePreviewTemp = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf").apply {
                    DocumentPreviewTempManager.writePreviewBytes(this, "ACTIVE_PREVIEW".toByteArray())
                }
                assertTrue(activePreviewTemp.exists())
            }

            // Trigger ON_STOP (backgrounding)
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity {
                assertFalse("Preview temp file must be purged on background/ON_STOP", activePreviewTemp.exists())
                assertTrue("User export must remain preserved on background", userExport.exists())
                assertEquals("KEEP_ON_BACKGROUND", userExport.readText())
            }

            scenario.moveToState(Lifecycle.State.DESTROYED)
        }
    }
}

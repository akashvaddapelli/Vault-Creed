package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.ExportDestination
import com.example.data.storage.model.ExportDestinationMode
import com.example.data.storage.model.StorageError
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.security.SessionManager
import com.example.ui.vault.BoundedImageDecoder
import com.example.ui.vault.document.DocumentPreviewTempManager
import com.example.ui.vault.email.AttachmentViewerState
import com.example.ui.vault.email.EmailVaultViewModel
import com.example.ui.vault.image.ImageGalleryViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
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
class ViewerMemoryAndTempFollowUpTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var storageService: StorageServiceImpl
    private lateinit var fakeEncryption: ControllableFakeEncryptionService
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var thumbnailService: ThumbnailServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var imageImportService: ImageImportServiceImpl
    private lateinit var emailImportService: EmailImportServiceImpl
    private lateinit var sessionManager: SessionManager
    private lateinit var vaultRoot: File
    private lateinit var previewDir: File
    private lateinit var thumbTempDir: File
    private lateinit var exportsDir: File
    private lateinit var permanentExportDir: File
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
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x55 }, "AES")
    ) : EncryptionService {
        var decryptEnteredBarrier: CompletableDeferred<Unit>? = null
        var decryptReleaseBarrier: CompletableDeferred<Unit>? = null
        var decryptPostComputeWait: Boolean = false
        var onBeforeReleaseHook: (() -> Unit)? = null
        val decryptedBuffers = Collections.synchronizedList(mutableListOf<ByteArray>())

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
                decryptedBuffers.add(plain)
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

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        if (Security.getProvider("AndroidKeyStore") == null) {
            Security.addProvider(TestAndroidKeyStoreProvider())
            installedTestKeyStoreProvider = true
        }
        context = ApplicationProvider.getApplicationContext()
        vaultRoot = File(context.filesDir, "vault").apply { deleteRecursively() }
        previewDir = DocumentPreviewTempManager.getPreviewTempDir(context).apply { deleteRecursively() }
        thumbTempDir = ThumbnailServiceImpl.getThumbnailTempDir(context).apply { deleteRecursively() }
        exportsDir = File(context.cacheDir, "vault_exports").apply { deleteRecursively() }
        permanentExportDir = File(context.filesDir, "user_permanent_exports").apply { deleteRecursively() }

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
        thumbnailService = ThumbnailServiceImpl(context, fakeEncryption)

        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = fakeEncryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )

        imageImportService = ImageImportServiceImpl(
            context = context,
            encryptionService = fakeEncryption,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = vaultDao,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService
        )

        emailImportService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )

        sessionManager = SessionManager(SessionStorageServiceImpl())
        sessionManager.startApplicationSession()
        sessionManager.startVaultSession()
    }

    private val storesToClear = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    @After
    fun tearDown() {
        storesToClear.forEach { runCatching { it.clear() } }
        storesToClear.clear()
        val jobs = trackedViewModelJobs.toList()
        trackedViewModelJobs.clear()
        runBlocking {
            withTimeout(5_000L) {
                jobs.forEach { it.join() }
            }
        }
        if (::db.isInitialized) {
            db.close()
        }
        vaultRoot.deleteRecursively()
        previewDir.deleteRecursively()
        thumbTempDir.deleteRecursively()
        exportsDir.deleteRecursively()
        permanentExportDir.deleteRecursively()
        File(context.cacheDir, "unrelated_cache.txt").delete()
        context.cacheDir.listFiles()?.forEach {
            if (it.name.startsWith("pdf_thumb_") || it.name.startsWith("vid_thumb_")) {
                it.delete()
            }
        }
        if (installedTestKeyStoreProvider) {
            Security.removeProvider("AndroidKeyStore")
            installedTestKeyStoreProvider = false
        }
        Dispatchers.resetMain()
    }

    private fun createImageGalleryViewModel(
        imageDecoder: (ByteArray, Int) -> BoundedImageDecoder.DecodeResult = { bytes, maxDim ->
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
        }
    ): ImageGalleryViewModel {
        val vm = ImageGalleryViewModel(
            imageImportService = imageImportService,
            storageRepository = storageRepository,
            metadataService = metadataService,
            trashService = trashService,
            exportService = exportService,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            integrityService = integrityService,
            sessionManager = sessionManager,
            cacheCleanupDispatcher = Dispatchers.IO,
            imageDecoder = imageDecoder
        )
        vm.viewModelScope.coroutineContext[Job]?.let { trackedViewModelJobs.add(it) }
        val store = ViewModelStore()
        store.put(UUID.randomUUID().toString(), vm)
        storesToClear.add(store)
        return vm
    }

    private fun createEmailVaultViewModel(
        imageDecoder: (ByteArray, Int) -> BoundedImageDecoder.DecodeResult = { bytes, maxDim ->
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
        }
    ): EmailVaultViewModel {
        val vm = EmailVaultViewModel(
            emailImportService = emailImportService,
            storageRepository = storageRepository,
            vaultDao = db.vaultDao(),
            metadataService = metadataService,
            storageService = storageService,
            trashService = trashService,
            exportService = exportService,
            encryptionService = fakeEncryption,
            integrityService = integrityService,
            auditLogService = auditLogService,
            sessionManager = sessionManager,
            securityPreferences = null,
            imageDecoder = imageDecoder,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        vm.viewModelScope.coroutineContext[Job]?.let { trackedViewModelJobs.add(it) }
        val store = ViewModelStore()
        store.put(UUID.randomUUID().toString(), vm)
        storesToClear.add(store)
        return vm
    }

    private suspend fun waitUntil(timeoutMs: Long = 4000L, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                throw AssertionError("Condition was not met within ${timeoutMs}ms")
            }
            delay(20)
        }
    }

    private fun createPngBytes(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private suspend fun saveEncryptedImage(name: String, rawBytes: ByteArray): VaultItemPayload.Image {
        val id = UUID.randomUUID().toString()
        val meta = BaseVaultItem(
            id = id,
            title = name,
            displayName = "$name.png",
            category = VaultCategoryType.IMAGES,
            status = VaultItemStatus.ACTIVE,
            sizeBytes = rawBytes.size.toLong()
        )
        val payload = VaultItemPayload.Image(
            metadata = meta,
            mimeType = "image/png",
            width = 16,
            height = 16
        )
        val saveResult = storageRepository.saveItem(payload, rawBytes)
        assertTrue("Failed to save encrypted image", saveResult.isSuccess)
        return payload
    }

    private suspend fun saveEncryptedAttachment(filename: String, rawBytes: ByteArray): String {
        val id = UUID.randomUUID().toString()
        val meta = BaseVaultItem(
            id = id,
            title = filename,
            category = VaultCategoryType.DOCUMENTS,
            status = VaultItemStatus.ACTIVE,
            sizeBytes = rawBytes.size.toLong()
        )
        val saveResult = storageRepository.saveItem(VaultItemPayload.Generic(meta), rawBytes)
        assertTrue("Failed to save encrypted attachment", saveResult.isSuccess)
        return id
    }

    // --- 1. ImageGalleryViewModel session lock, ID change, cancellation, buffer zeroing ---

    @Test
    fun `ImageGalleryViewModel openImageViewer refuses decrypt when vault session is locked`() = runBlocking {
        val viewModel = createImageGalleryViewModel()
        val item = saveEncryptedImage("locked_photo", createPngBytes(32, 32))
        sessionManager.lockVaultSessionNow()

        viewModel.openImageViewer(item)
        delay(50)

        assertNull(viewModel.activeViewerItem.value)
        assertNull(viewModel.viewerDecryptedBitmap.value)
        assertFalse(viewModel.viewerLoading.value)
        assertEquals("Vault session is locked or inactive.", viewModel.viewerError.value)
    }

    @Test
    fun `ImageGalleryViewModel vault lock during in-flight decrypt cancels job and leaves viewer clear`() = runBlocking {
        val viewModel = createImageGalleryViewModel()
        val item = saveEncryptedImage("inflight_lock", createPngBytes(32, 32))

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fakeEncryption.decryptEnteredBarrier = entered
        fakeEncryption.decryptReleaseBarrier = release

        viewModel.openImageViewer(item)
        entered.await()

        sessionManager.lockVaultSessionNow()
        release.complete(Unit)
        delay(100)

        assertNull("Active item must be cleared on lock", viewModel.activeViewerItem.value)
        assertNull("Cancelled decrypt must not populate bitmap", viewModel.viewerDecryptedBitmap.value)
        assertFalse(viewModel.viewerLoading.value)
    }

    @Test
    fun `ImageGalleryViewModel session ID rotation during decrypt disposes late result and zeroes buffer`() = runBlocking {
        val viewModel = createImageGalleryViewModel()
        val item = saveEncryptedImage("rotated_session", createPngBytes(32, 32))

        fakeEncryption.decryptPostComputeWait = true
        fakeEncryption.onBeforeReleaseHook = {
            sessionManager.lockVaultSessionNow()
            sessionManager.startVaultSession()
        }

        viewModel.openImageViewer(item)
        waitUntil {
            val snapshot = synchronized(fakeEncryption.decryptedBuffers) { fakeEncryption.decryptedBuffers.toList() }
            snapshot.isNotEmpty() && snapshot.all { buf -> buf.all { it == 0.toByte() } }
        }

        assertNull("Late bitmap must be disposed when vault session ID rotates", viewModel.viewerDecryptedBitmap.value)
        assertNull("Stale active item must be cleared when session ID rotates", viewModel.activeViewerItem.value)
        assertFalse(viewModel.viewerLoading.value)
        val snapshot = synchronized(fakeEncryption.decryptedBuffers) { fakeEncryption.decryptedBuffers.toList() }
        assertTrue("Decrypt should have produced at least one buffer", snapshot.isNotEmpty())
        assertTrue("All decrypted byte buffers must be zeroed on late disposal", snapshot.all { buf -> buf.all { it == 0.toByte() } })
    }

    @Test
    fun `ImageGalleryViewModel openImageViewer zeroes decrypted byte buffer after normal decode and on malformed decode`() = runBlocking {
        var capturedValidBytes: ByteArray? = null
        val viewModel = createImageGalleryViewModel { bytes, maxDim ->
            capturedValidBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
        }
        val validItem = saveEncryptedImage("valid_img", createPngBytes(64, 64))

        viewModel.openImageViewer(validItem)
        waitUntil { viewModel.viewerDecryptedBitmap.value != null }

        assertNotNull(capturedValidBytes)
        assertTrue("Decrypted byte buffer must be zeroed immediately after decode", capturedValidBytes!!.all { it == 0.toByte() })

        viewModel.closeImageViewer()

        var capturedCorruptBytes: ByteArray? = null
        val corruptViewModel = createImageGalleryViewModel { bytes, maxDim ->
            capturedCorruptBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim) { _, _ -> null }
        }
        val corruptItem = saveEncryptedImage("corrupt_img", "NOT_A_PNG_PAYLOAD".toByteArray())
        corruptViewModel.openImageViewer(corruptItem)
        waitUntil { corruptViewModel.viewerError.value != null }

        assertNotNull(capturedCorruptBytes)
        assertTrue("Decrypted byte buffer must also be zeroed on malformed image", capturedCorruptBytes!!.all { it == 0.toByte() })
        assertNull(corruptViewModel.viewerDecryptedBitmap.value)
    }

    // --- 2. Bounded image decoding & OOM safety ---

    @Test
    fun `BoundedImageDecoder computes power-of-two sample sizes and downsamples oversized PNG`() {
        assertEquals(1, BoundedImageDecoder.calculateInSampleSize(1024, 768, 2048))
        assertEquals(1, BoundedImageDecoder.calculateInSampleSize(2048, 2048, 2048))
        assertEquals(2, BoundedImageDecoder.calculateInSampleSize(2049, 1000, 2048))
        assertEquals(2, BoundedImageDecoder.calculateInSampleSize(4096, 4096, 2048))
        assertEquals(4, BoundedImageDecoder.calculateInSampleSize(4097, 3000, 2048))

        assertTrue(BoundedImageDecoder.decodeByteArrayBounded(ByteArray(0)) is BoundedImageDecoder.DecodeResult.InvalidOrCorrupt)

        val oversizedPng = createPngBytes(2400, 2200)
        val result = BoundedImageDecoder.decodeByteArrayBounded(oversizedPng, maxDimensionPx = 2048)
        assertTrue("Expected Success decode result, got $result", result is BoundedImageDecoder.DecodeResult.Success)
        val success = result as BoundedImageDecoder.DecodeResult.Success
        assertEquals(2, success.inSampleSize)
        assertEquals(2400, success.originalWidth)
        assertEquals(2200, success.originalHeight)
        assertTrue("Decoded width (${success.bitmap.width}) must be <= 2048", success.bitmap.width <= 2048)
        assertTrue("Decoded height (${success.bitmap.height}) must be <= 2048", success.bitmap.height <= 2048)
        success.bitmap.recycle()
    }

    @Test
    fun `ImageGalleryViewModel downsamples oversized image and handles OOM safely without crashing`() = runBlocking {
        var capturedNormalBytes: ByteArray? = null
        val viewModel = createImageGalleryViewModel { bytes, maxDim ->
            capturedNormalBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
        }
        val oversizedItem = saveEncryptedImage("huge_photo", createPngBytes(2200, 2200))

        viewModel.openImageViewer(oversizedItem)
        waitUntil { viewModel.viewerDecryptedBitmap.value != null }

        val bmp = viewModel.viewerDecryptedBitmap.value!!
        assertTrue("Gallery bitmap width (${bmp.width}) must be <= 2048", bmp.width <= 2048)
        assertTrue("Gallery bitmap height (${bmp.height}) must be <= 2048", bmp.height <= 2048)
        assertTrue(capturedNormalBytes!!.all { it == 0.toByte() })
        viewModel.closeImageViewer()

        var capturedOomBytes: ByteArray? = null
        val oomViewModel = createImageGalleryViewModel { bytes, maxDim ->
            capturedOomBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim) { _, opts ->
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 4096
                    opts.outHeight = 4096
                    null
                } else {
                    throw OutOfMemoryError("Simulated OOM in gallery viewer")
                }
            }
        }
        oomViewModel.openImageViewer(oversizedItem)
        waitUntil { oomViewModel.viewerError.value != null }

        assertNull(oomViewModel.viewerDecryptedBitmap.value)
        assertFalse(oomViewModel.viewerLoading.value)
        assertTrue(
            "Expected clear OOM message, got: ${oomViewModel.viewerError.value}",
            oomViewModel.viewerError.value!!.contains("too large", ignoreCase = true)
        )
        assertTrue(capturedOomBytes!!.all { it == 0.toByte() })
    }

    @Test
    fun `EmailVaultViewModel openAttachment downsamples oversized image and handles OOM safely`() = runBlocking {
        val oversizedBytes = createPngBytes(2400, 2100)
        val attachId = saveEncryptedAttachment("oversized.png", oversizedBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "oversized.png",
            mimeType = "image/png",
            sizeBytes = oversizedBytes.size.toLong(),
            encryptedFileRef = attachId
        )
        val emailPayload = EmailContentPayload(
            emailAddress = "img@example.com",
            displayName = "Image Account",
            provider = "Gmail",
            recoveryEmail = "rec@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Image Account", emailPayload, false, false, emptyList()).getOrThrow()

        var capturedEmailImageBytes: ByteArray? = null
        val viewModel = createEmailVaultViewModel { bytes, maxDim ->
            capturedEmailImageBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim)
        }
        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.ImagePreview }

        val preview = viewModel.activeAttachmentState.value as AttachmentViewerState.ImagePreview
        assertTrue("Attachment bitmap width (${preview.bitmap.width}) must be <= 2048", preview.bitmap.width <= 2048)
        assertTrue("Attachment bitmap height (${preview.bitmap.height}) must be <= 2048", preview.bitmap.height <= 2048)
        assertTrue(capturedEmailImageBytes!!.all { it == 0.toByte() })
        viewModel.dismissAttachmentViewer()

        var capturedOomBytes: ByteArray? = null
        val oomViewModel = createEmailVaultViewModel { bytes, maxDim ->
            capturedOomBytes = bytes
            BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim) { _, opts ->
                if (opts.inJustDecodeBounds) {
                    opts.outWidth = 4096
                    opts.outHeight = 4096
                    null
                } else {
                    throw OutOfMemoryError("Simulated OOM in attachment viewer")
                }
            }
        }
        oomViewModel.selectEmail(emailItem.id)
        waitUntil { oomViewModel.activeEmailContent.value != null }

        oomViewModel.openAttachment(attachment)
        waitUntil { oomViewModel.activeAttachmentState.value is AttachmentViewerState.Error }

        val err = oomViewModel.activeAttachmentState.value as AttachmentViewerState.Error
        assertTrue(
            "Expected clear OOM error message, got: ${err.message}",
            err.message.contains("too large", ignoreCase = true)
        )
        assertTrue(capturedOomBytes!!.all { it == 0.toByte() })
    }

    // --- 3. ImageGalleryViewModel.onCleared() actually executes cache cleanup without touching user exports ---

    @Test
    fun `ImageGalleryViewModel onCleared completes export cache cleanup without deleting user-requested permanent exports`() = runBlocking {
        val item = saveEncryptedImage("shareable", "FAKE_IMAGE_BYTES".toByteArray())

        // Create temporary share cache file (vault_exports/) AND user-requested PERMANENT_STORAGE export
        val tempShareResult = exportService.exportItem(
            item.metadata.id,
            ExportDestination(mode = ExportDestinationMode.TEMPORARY_CACHE)
        )
        assertTrue(tempShareResult.isSuccess)
        val tempShareFile = File(tempShareResult.getOrThrow())
        assertTrue("Temporary export cache file must exist before onCleared", tempShareFile.exists())

        permanentExportDir.mkdirs()
        val permanentTarget = File(permanentExportDir, "user_saved_copy.png")
        val permanentResult = exportService.exportItem(
            item.metadata.id,
            ExportDestination(
                mode = ExportDestinationMode.PERMANENT_STORAGE,
                targetUriPath = permanentTarget.absolutePath
            )
        )
        assertTrue(permanentResult.isSuccess)
        assertTrue("Permanent user export must exist before onCleared", permanentTarget.exists())

        val unrelatedCache = File(context.cacheDir, "unrelated_cache.txt").apply {
            writeText("KEEP_UNRELATED")
        }

        val viewModel = createImageGalleryViewModel()
        val store = ViewModelStore()
        store.put("gallery", viewModel)
        // Clearing ViewModelStore cancels viewModelScope and invokes onCleared() just like real lifecycle destruction
        store.clear()

        waitUntil { !tempShareFile.exists() }
        assertFalse("Temp share cache must be cleared after onCleared()", tempShareFile.exists())
        assertTrue("User-requested permanent export must be preserved", permanentTarget.exists())
        assertTrue("Unrelated cache file must be preserved", unrelatedCache.exists())
    }

    // --- 4. ThumbnailServiceImpl PDF & video temp file isolation, finally cleanup, and startup purge ---

    @Test
    fun `ThumbnailServiceImpl isolates PDF and video temp files in thumbnail_temp and cleans up in finally on failure`() = runBlocking {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_export.pdf").apply { writeText("KEEP_EXPORT") }

        val tempProbe = ThumbnailServiceImpl.createThumbnailTempFile(context, "pdf_thumb_probe", ".pdf")
        assertEquals(ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME, tempProbe.parentFile?.name)
        tempProbe.delete()

        val pdfResult = thumbnailService.generatePdfThumbnail("bad-pdf-1", "NOT_A_VALID_PDF".toByteArray())
        assertTrue("Malformed PDF should fail safely", pdfResult.isFailure)
        assertTrue(
            "PDF failure must still wipe and delete temp file in thumbnail_temp",
            thumbTempDir.listFiles()?.isEmpty() ?: true
        )
        assertFalse(
            "PDF thumbnail temp file must never be placed directly in cacheDir root",
            context.cacheDir.listFiles()?.any { it.name.startsWith("pdf_thumb_") } == true
        )

        val videoResult = thumbnailService.generateVideoThumbnailFromBytes("bad-vid-1", "NOT_A_VALID_VIDEO".toByteArray())
        assertTrue("Malformed video should fail safely", videoResult.isFailure)
        assertTrue(
            "Video failure must still wipe and delete temp file in thumbnail_temp",
            thumbTempDir.listFiles()?.isEmpty() ?: true
        )
        assertFalse(
            "Video thumbnail temp file must never be placed directly in cacheDir root",
            context.cacheDir.listFiles()?.any { it.name.startsWith("vid_thumb_") } == true
        )

        assertTrue("User export must remain untouched", userExport.exists())
        assertEquals("KEEP_EXPORT", userExport.readText())
    }

    @Test
    fun `ThumbnailServiceImpl cleans up temp file in thumbnail_temp on success without touching exports`() = runBlocking {
        exportsDir.mkdirs()
        val userExport = File(exportsDir, "user_video_export.mp4").apply { writeText("KEEP_VIDEO_EXPORT") }

        var observedTempPath: String? = null
        val successThumbService = ThumbnailServiceImpl(
            context = context,
            encryptionService = fakeEncryption,
            videoFrameExtractor = { path ->
                observedTempPath = path
                Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            }
        )

        val result = successThumbService.generateVideoThumbnailFromBytes("good-vid-1", "VIDEO_BYTES_PAYLOAD".toByteArray())
        assertTrue("Video thumbnail generation should succeed", result.isSuccess)
        assertTrue("Encrypted thumbnail should be persisted", successThumbService.hasThumbnail("good-vid-1"))

        assertNotNull("Temp file path should have been passed to extractor", observedTempPath)
        val observedFile = File(observedTempPath!!)
        assertEquals(ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME, observedFile.parentFile?.name)
        assertTrue(observedFile.name.startsWith("vid_thumb_"))
        assertFalse("Temp file must be deleted after success", observedFile.exists())
        assertTrue("thumbnail_temp directory must be empty after completion", thumbTempDir.listFiles()?.isEmpty() ?: true)
        assertTrue("User export must remain untouched", userExport.exists())
        assertEquals("KEEP_VIDEO_EXPORT", userExport.readText())
    }

    @Test
    fun `MainActivity startup purges orphaned thumbnail_temp and decrypted_preview_temp files while preserving exports`() {
        exportsDir.mkdirs()
        val cachedExport = File(exportsDir, "user_share.pdf").apply { writeText("KEEP_CACHE_EXPORT") }
        permanentExportDir.mkdirs()
        val permanentExport = File(permanentExportDir, "user_perm.png").apply { writeText("KEEP_PERM_EXPORT") }
        val unrelated = File(context.cacheDir, "unrelated_cache.txt").apply { writeText("KEEP_UNRELATED") }

        val orphanThumbPdf = ThumbnailServiceImpl.createThumbnailTempFile(context, "pdf_thumb_crash", ".pdf").apply {
            writeBytes("ORPHAN_PDF_THUMB".toByteArray())
        }
        val orphanThumbVid = ThumbnailServiceImpl.createThumbnailTempFile(context, "vid_thumb_crash", ".tmp").apply {
            writeBytes("ORPHAN_VID_THUMB".toByteArray())
        }
        val orphanPreview = DocumentPreviewTempManager.createPreviewTempFile(context, "pdf", ".pdf").apply {
            DocumentPreviewTempManager.writePreviewBytes(this, "ORPHAN_DOC_PREVIEW".toByteArray())
        }
        assertTrue(orphanThumbPdf.exists())
        assertTrue(orphanThumbVid.exists())
        assertTrue(orphanPreview.exists())

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertFalse("Orphaned PDF thumbnail temp must be purged on startup", orphanThumbPdf.exists())
                assertFalse("Orphaned video thumbnail temp must be purged on startup", orphanThumbVid.exists())
                assertFalse("Orphaned doc preview temp must be purged on startup", orphanPreview.exists())
                assertTrue("Cached share export must be preserved on startup", cachedExport.exists())
                assertTrue("Permanent export must be preserved on startup", permanentExport.exists())
                assertTrue("Unrelated cache file must be preserved on startup", unrelated.exists())
            }
            scenario.moveToState(Lifecycle.State.DESTROYED)
        }
    }
}

package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.StorageError
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import com.example.security.SessionManager
import com.example.ui.vault.BoundedImageDecoder
import com.example.ui.vault.email.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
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
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EmailAttachmentViewerTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var storageService: StorageServiceImpl
    private lateinit var fakeEncryptionService: FakeEncryptionService
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl
    private lateinit var emailImportService: EmailImportServiceImpl
    private lateinit var sessionManager: SessionManager
    private lateinit var viewModel: EmailVaultViewModel
    private lateinit var vaultRoot: File
    private val testDispatcher = UnconfinedTestDispatcher()
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val trackedViewModelJobs = mutableListOf<Job>()

    private fun <T : ViewModel> trackViewModel(vm: T): T {
        vm.viewModelScope.coroutineContext[Job]?.let { trackedViewModelJobs.add(it) }
        val store = ViewModelStore()
        store.put(UUID.randomUUID().toString(), vm)
        viewModelStores.add(store)
        return vm
    }

    private class FakeEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x42 }, "AES")
    ) : EncryptionService {
        var failDecrypt: Boolean = false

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
            if (failDecrypt) {
                return Result.failure(StorageError.CorruptedData("Simulated decryption failure"))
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

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        vaultRoot = File(context.filesDir, "vault")
        vaultRoot.deleteRecursively()

        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()

        storageService = StorageServiceImpl(context)
        fakeEncryptionService = FakeEncryptionService()
        metadataService = MetadataServiceImpl(vaultDao)
        integrityService = IntegrityServiceImpl(storageService, metadataService, fakeEncryptionService)
        trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        auditLogService = AuditLogServiceImpl(auditDao)
        exportService = ExportServiceImpl(context, storageService, fakeEncryptionService, metadataService)

        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = fakeEncryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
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

        viewModel = trackViewModel(
            EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = storageRepository,
                vaultDao = vaultDao,
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = fakeEncryptionService,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager,
                securityPreferences = null,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher
            )
        )
    }

    @After
    fun tearDown() {
        try {
            viewModelStores.forEach { runCatching { it.clear() } }
            viewModelStores.clear()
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
        } finally {
            Dispatchers.resetMain()
        }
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

    private suspend fun saveEncryptedAttachmentPayload(filename: String, rawBytes: ByteArray): String {
        val attachmentId = UUID.randomUUID().toString()
        val meta = BaseVaultItem(
            id = attachmentId,
            title = filename,
            category = VaultCategoryType.DOCUMENTS,
            status = VaultItemStatus.ACTIVE,
            sizeBytes = rawBytes.size.toLong()
        )
        val payload = VaultItemPayload.Generic(meta)
        val result = storageRepository.saveItem(payload, rawBytes)
        assertTrue("Attachment payload save failed", result.isSuccess)
        return attachmentId
    }

    private fun createSamplePngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        val bytes = stream.toByteArray()
        bitmap.recycle()
        return bytes
    }

    @Test
    fun testDetermineAttachmentFormat_allCategories() {
        val textAttach1 = EmailAttachment("1", "notes.txt", "text/plain", 100, "1")
        val textAttach2 = EmailAttachment("2", "config.json", "application/json", 100, "2")
        val textAttach3 = EmailAttachment("3", "data.csv", "text/csv", 100, "3")
        val textAttach4 = EmailAttachment("4", "schema.xml", "application/xml", 100, "4")
        val textAttach5 = EmailAttachment("5", "script.sh", "application/x-sh", 100, "5")

        assertEquals(SupportedAttachmentFormat.TEXT, determineAttachmentFormat(textAttach1))
        assertEquals(SupportedAttachmentFormat.TEXT, determineAttachmentFormat(textAttach2))
        assertEquals(SupportedAttachmentFormat.TEXT, determineAttachmentFormat(textAttach3))
        assertEquals(SupportedAttachmentFormat.TEXT, determineAttachmentFormat(textAttach4))
        assertEquals(SupportedAttachmentFormat.TEXT, determineAttachmentFormat(textAttach5))

        val imgAttach1 = EmailAttachment("6", "photo.png", "image/png", 100, "6")
        val imgAttach2 = EmailAttachment("7", "picture.jpg", "image/jpeg", 100, "7")
        val imgAttach3 = EmailAttachment("8", "graphic.webp", "image/webp", 100, "8")
        val imgAttach4 = EmailAttachment("9", "anim.gif", "image/gif", 100, "9")

        assertEquals(SupportedAttachmentFormat.IMAGE, determineAttachmentFormat(imgAttach1))
        assertEquals(SupportedAttachmentFormat.IMAGE, determineAttachmentFormat(imgAttach2))
        assertEquals(SupportedAttachmentFormat.IMAGE, determineAttachmentFormat(imgAttach3))
        assertEquals(SupportedAttachmentFormat.IMAGE, determineAttachmentFormat(imgAttach4))

        val unsuppAttach1 = EmailAttachment("10", "contract.pdf", "application/pdf", 100, "10")
        val unsuppAttach2 = EmailAttachment("11", "app.apk", "application/vnd.android.package-archive", 100, "11")
        val unsuppAttach3 = EmailAttachment("12", "report.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 100, "12")
        val unsuppAttach4 = EmailAttachment("13", "archive.zip", "application/zip", 100, "13")
        val unsuppAttach5 = EmailAttachment("14", "clip.mp4", "video/mp4", 100, "14")
        val unsuppAttach6 = EmailAttachment("15", "audio.mp3", "audio/mpeg", 100, "15")

        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach1))
        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach2))
        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach3))
        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach4))
        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach5))
        assertEquals(SupportedAttachmentFormat.UNSUPPORTED, determineAttachmentFormat(unsuppAttach6))
    }

    @Test
    fun testOpenTextAttachment_success() = runBlocking {
        val textBytes = "Confidential Recovery Token: XYZ-9988-ABC".toByteArray(Charsets.UTF_8)
        val attachId = saveEncryptedAttachmentPayload("tokens.txt", textBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "tokens.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "admin@example.com",
            displayName = "Admin Mailbox",
            provider = "ProtonMail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val createResult = emailImportService.createEmailAccount("Admin Mailbox", emailPayload, false, false, emptyList())
        val emailItem = createResult.getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        val state = viewModel.activeAttachmentState.value as AttachmentViewerState.TextPreview
        assertEquals("tokens.txt", state.attachment.filename)
        assertEquals("Confidential Recovery Token: XYZ-9988-ABC", state.textContent)
        assertFalse("Should not be truncated", state.isTruncated)
    }

    @Test
    fun testOpenLargeTextAttachment_truncated() = runBlocking {
        val largeSize = MAX_PREVIEW_TEXT_BYTES + 1024
        val largeBytes = ByteArray(largeSize) { (it % 26 + 'a'.code).toByte() }
        val attachId = saveEncryptedAttachmentPayload("large_log.txt", largeBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "large_log.txt",
            mimeType = "text/plain",
            sizeBytes = largeBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "logs@example.com",
            displayName = "Server Logs",
            provider = "Generic IMAP",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Server Logs", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        val state = viewModel.activeAttachmentState.value as AttachmentViewerState.TextPreview
        assertTrue("Large file must be marked truncated", state.isTruncated)
        assertEquals(MAX_PREVIEW_TEXT_BYTES, state.textContent.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun testOpenImageAttachment_success() = runBlocking {
        val pngBytes = createSamplePngBytes()
        val attachId = saveEncryptedAttachmentPayload("badge.png", pngBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "badge.png",
            mimeType = "image/png",
            sizeBytes = pngBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "graphic@example.com",
            displayName = "Graphic Mail",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Graphic Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.ImagePreview }

        val state = viewModel.activeAttachmentState.value as AttachmentViewerState.ImagePreview
        assertEquals("badge.png", state.attachment.filename)
        assertNotNull(state.bitmap)
        assertEquals(16, state.bitmap.width)
        assertEquals(16, state.bitmap.height)
        assertFalse(state.bitmap.isRecycled)
    }

    @Test
    fun testOpenUnsupportedAttachment_restrictedNoticeWithoutDiskLeakage() = runBlocking {
        val pdfBytes = "Fake PDF content stream".toByteArray(Charsets.UTF_8)
        val attachId = saveEncryptedAttachmentPayload("invoice.pdf", pdfBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "invoice.pdf",
            mimeType = "application/pdf",
            sizeBytes = pdfBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "billing@example.com",
            displayName = "Billing Mail",
            provider = "Outlook",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Billing Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.UnsupportedFormat }

        val state = viewModel.activeAttachmentState.value as AttachmentViewerState.UnsupportedFormat
        assertEquals("invoice.pdf", state.attachment.filename)
        assertTrue(state.reason.contains("restricted in-memory"))

        // Verify no plaintext file was created on disk in cache or filesDir
        val cacheFiles = context.cacheDir.walkTopDown().filter { it.isFile && it.name.contains("invoice") }.toList()
        assertTrue("Plaintext file must never be written to cache for unsupported formats", cacheFiles.isEmpty())
    }

    @Test
    fun testOpenUnownedAttachment_accessDenied() = runBlocking {
        val textBytes = "Top Secret".toByteArray()
        val attachId = saveEncryptedAttachmentPayload("secret.txt", textBytes)
        val unownedAttachment = EmailAttachment(
            id = attachId,
            filename = "secret.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        // Email 1 has no attachments
        val emailPayload1 = EmailContentPayload(
            emailAddress = "user1@example.com",
            displayName = "User 1",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = emptyList()
        )
        val emailItem1 = emailImportService.createEmailAccount("User 1", emailPayload1, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem1.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(unownedAttachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.Error }

        val errorState = viewModel.activeAttachmentState.value as AttachmentViewerState.Error
        assertTrue("Must reject unowned attachment with access denied", errorState.message.contains("Access denied"))
    }

    @Test
    fun testOpenMissingAttachment_reportsError() = runBlocking {
        val nonExistentId = UUID.randomUUID().toString()
        val bogusAttachment = EmailAttachment(
            id = nonExistentId,
            filename = "missing.txt",
            mimeType = "text/plain",
            sizeBytes = 128,
            encryptedFileRef = nonExistentId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "broken@example.com",
            displayName = "Broken Mail",
            provider = "Generic",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(bogusAttachment)
        )
        val emailItem = emailImportService.createEmailAccount("Broken Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(bogusAttachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.Error }

        val errorState = viewModel.activeAttachmentState.value as AttachmentViewerState.Error
        assertTrue(errorState.message.contains("Could not retrieve attachment data"))
    }

    @Test
    fun testDismissAttachmentViewer_clearsStateAndRecyclesBitmap() = runBlocking {
        val pngBytes = createSamplePngBytes()
        val attachId = saveEncryptedAttachmentPayload("dismiss_test.png", pngBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "dismiss_test.png",
            mimeType = "image/png",
            sizeBytes = pngBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "dismiss@example.com",
            displayName = "Dismiss Test",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Dismiss Test", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.ImagePreview }

        val imageState = viewModel.activeAttachmentState.value as AttachmentViewerState.ImagePreview
        val bitmap = imageState.bitmap
        assertFalse(bitmap.isRecycled)

        viewModel.dismissAttachmentViewer()
        assertNull("Attachment state must be null after dismiss", viewModel.activeAttachmentState.value)
        assertTrue("Bitmap must be recycled on dismiss", bitmap.isRecycled)
    }

    @Test
    fun testSessionLoss_dismissesViewerAndPurgesContent() = runBlocking {
        val textBytes = "Temporary Credential".toByteArray()
        val attachId = saveEncryptedAttachmentPayload("temp.txt", textBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "temp.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "session@example.com",
            displayName = "Session Mail",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Session Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        // Lock vault session now
        sessionManager.lockVaultSessionNow()

        waitUntil { viewModel.activeAttachmentState.value == null }
        assertNull("Attachment state must be purged on session lock", viewModel.activeAttachmentState.value)
        assertNull("Active email content must be purged on session lock", viewModel.activeEmailContent.value)
    }

    @Test
    fun testOpenAttachment_whenVaultSessionLocked_failsImmediately() = runBlocking {
        val textBytes = "Secret".toByteArray()
        val attachId = saveEncryptedAttachmentPayload("lock_test.txt", textBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "lock_test.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        // Lock vault session first
        sessionManager.lockVaultSessionNow()

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.Error }

        val errorState = viewModel.activeAttachmentState.value as AttachmentViewerState.Error
        assertTrue("Must indicate vault session is locked", errorState.message.contains("Vault session is locked or inactive"))
    }

    @Test
    fun testDeleteActiveAttachment_dismissesViewer() = runBlocking {
        val textBytes = "Delete Me".toByteArray()
        val attachId = saveEncryptedAttachmentPayload("delete_me.txt", textBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "delete_me.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "delete@example.com",
            displayName = "Delete Mail",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Delete Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        viewModel.deleteAttachmentFromEmail(attachment.id)
        waitUntil { viewModel.activeAttachmentState.value == null }
        assertNull("Viewer must be dismissed when active attachment is deleted", viewModel.activeAttachmentState.value)
    }

    @Test
    fun testEmailSelectionChange_dismissesViewer() = runBlocking {
        val textBytes = "Email Switch Test".toByteArray()
        val attachId = saveEncryptedAttachmentPayload("switch.txt", textBytes)
        val attachment = EmailAttachment(
            id = attachId,
            filename = "switch.txt",
            mimeType = "text/plain",
            sizeBytes = textBytes.size.toLong(),
            encryptedFileRef = attachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "switch@example.com",
            displayName = "Switch Mail",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(attachment)
        )
        val emailItem = emailImportService.createEmailAccount("Switch Mail", emailPayload, false, false, emptyList()).getOrThrow()

        viewModel.selectEmail(emailItem.id)
        waitUntil { viewModel.activeEmailContent.value != null }

        viewModel.openAttachment(attachment)
        waitUntil { viewModel.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        // Switch email selection to null
        viewModel.selectEmail(null)
        assertNull("Viewer must be dismissed when email is deselected", viewModel.activeAttachmentState.value)
    }

    @Test
    fun testOpenAttachment_zeroesDecryptedBytesStrictlyBeforePublishingState() = runBlocking {
        val textPlain = "SENSITIVE_ATTACHMENT_LINE".toByteArray()
        val textAttachId = saveEncryptedAttachmentPayload("zero_order.txt", textPlain)
        val textAttachment = EmailAttachment(
            id = textAttachId,
            filename = "zero_order.txt",
            mimeType = "text/plain",
            sizeBytes = textPlain.size.toLong(),
            encryptedFileRef = textAttachId
        )

        val pngBytes = createSamplePngBytes()
        val imgAttachId = saveEncryptedAttachmentPayload("zero_order.png", pngBytes)
        val imgAttachment = EmailAttachment(
            id = imgAttachId,
            filename = "zero_order.png",
            mimeType = "image/png",
            sizeBytes = pngBytes.size.toLong(),
            encryptedFileRef = imgAttachId
        )

        val emailPayload = EmailContentPayload(
            emailAddress = "order@example.com",
            displayName = "Order Mail",
            provider = "Gmail",
            recoveryEmail = "recovery@example.com",
            attachments = listOf(textAttachment, imgAttachment)
        )
        val emailItem = emailImportService.createEmailAccount("Order Mail", emailPayload, false, false, emptyList()).getOrThrow()

        var latestDecryptedBytes: ByteArray? = null
        val trackingEncryption = object : EncryptionService by fakeEncryptionService {
            override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> {
                val res = fakeEncryptionService.decrypt(ciphertext)
                if (res.isSuccess) {
                    latestDecryptedBytes = res.getOrThrow()
                }
                return res
            }
        }
        val trackingRepo = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = trackingEncryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )

        val observations = mutableListOf<Pair<String, Boolean>>()

        // 1. TextPreview + ImagePreview VM
        val vm = trackViewModel(
            EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = trackingRepo,
                vaultDao = db.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = trackingEncryption,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager,
                securityPreferences = null,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher
            )
        )
        val collectorJob = launch(Dispatchers.Unconfined) {
            vm.activeAttachmentState.onEach { state ->
                if (state is AttachmentViewerState.TextPreview ||
                    state is AttachmentViewerState.ImagePreview ||
                    state is AttachmentViewerState.Error
                ) {
                    val buf = latestDecryptedBytes
                    observations.add(state::class.simpleName.orEmpty() to (buf != null && buf.all { it == 0.toByte() }))
                }
            }.launchIn(this)
        }

        vm.selectEmail(emailItem.id)
        waitUntil { vm.activeEmailContent.value != null }

        vm.openAttachment(textAttachment)
        waitUntil { vm.activeAttachmentState.value is AttachmentViewerState.TextPreview }

        vm.openAttachment(imgAttachment)
        waitUntil { vm.activeAttachmentState.value is AttachmentViewerState.ImagePreview }
        collectorJob.cancel()

        // 2. Image Error (OOM) ordering
        val oomVm = trackViewModel(
            EmailVaultViewModel(
                emailImportService = emailImportService,
                storageRepository = trackingRepo,
                vaultDao = db.vaultDao(),
                metadataService = metadataService,
                storageService = storageService,
                trashService = trashService,
                exportService = exportService,
                encryptionService = trackingEncryption,
                integrityService = integrityService,
                auditLogService = auditLogService,
                sessionManager = sessionManager,
                securityPreferences = null,
                imageDecoder = { bytes, maxDim ->
                    BoundedImageDecoder.decodeByteArrayBounded(bytes, maxDim) { _, opts ->
                        if (opts.inJustDecodeBounds) {
                            opts.outWidth = 2048
                            opts.outHeight = 2048
                            null
                        } else {
                            throw OutOfMemoryError("Simulated OOM")
                        }
                    }
                },
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher
            )
        )
        val oomCollectorJob = launch(Dispatchers.Unconfined) {
            oomVm.activeAttachmentState.onEach { state ->
                if (state is AttachmentViewerState.Error) {
                    val buf = latestDecryptedBytes
                    observations.add("Error" to (buf != null && buf.all { it == 0.toByte() }))
                }
            }.launchIn(this)
        }
        oomVm.selectEmail(emailItem.id)
        waitUntil { oomVm.activeEmailContent.value != null }

        oomVm.openAttachment(imgAttachment)
        waitUntil { oomVm.activeAttachmentState.value is AttachmentViewerState.Error }
        oomCollectorJob.cancel()

        assertTrue("Expected TextPreview zero-before-publish observation", observations.any { it.first == "TextPreview" && it.second })
        assertTrue("Expected ImagePreview zero-before-publish observation", observations.any { it.first == "ImagePreview" && it.second })
        assertTrue("Expected Error zero-before-publish observation", observations.any { it.first == "Error" && it.second })
        assertTrue(
            "Every published terminal attachment state must observe an already-zeroed byte buffer: $observations",
            observations.all { it.second }
        )
    }
}

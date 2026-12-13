package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.ui.theme.AndroidHelperTheme
import com.example.ui.vault.image.ImageGalleryViewModel
import com.example.ui.vault.image.SecureImageViewer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h1600dp")
class SecureImageViewerIntegrityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var storageService: StorageServiceImpl
    private lateinit var fakeEncryptionService: FakeEncryptionService
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var viewModel: ImageGalleryViewModel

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

    private fun sha256Hex(data: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    }

    private suspend fun awaitVerifyState(itemId: String): IntegrityVerificationState {
        viewModel.verifyImageIntegrity(itemId)
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val current = viewModel.integrityCheckState.value
            if (current != null && current.first == itemId && current.second != null) {
                return current.second!!
            }
            delay(15)
        }
        error("Timed out waiting for integrityCheckState for $itemId; current=${viewModel.integrityCheckState.value}")
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "vault").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val vaultDao = db.vaultDao()
        val auditDao = db.auditLogDao()

        fakeEncryptionService = FakeEncryptionService()
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(vaultDao)
        integrityService = IntegrityServiceImpl(storageService, metadataService, fakeEncryptionService)
        val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(auditDao)
        val thumbnailService = ThumbnailServiceImpl(context, fakeEncryptionService)
        val exportService = ExportServiceImpl(context, storageService, fakeEncryptionService, metadataService)
        val imageImportService = ImageImportServiceImpl(
            context = context,
            encryptionService = fakeEncryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = vaultDao,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService
        )
        val storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = fakeEncryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )

        viewModel = ImageGalleryViewModel(
            imageImportService = imageImportService,
            storageRepository = storageRepository,
            metadataService = metadataService,
            trashService = trashService,
            exportService = exportService,
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            integrityService = integrityService
        )
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "vault").deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `ImageGalleryViewModel verifyImageIntegrity maps all production outcomes accurately`() = runBlocking {
        val raw = "Image bytes".toByteArray(Charsets.UTF_8)
        val sha = sha256Hex(raw)
        val tampered = "Tampered image bytes".toByteArray(Charsets.UTF_8)

        // 1. VERIFIED
        metadataService.saveMetadata(BaseVaultItem(id = "vm-verified", title = "V", category = VaultCategoryType.IMAGES, checksum = sha))
        storageService.writeEncryptedPayload("vm-verified", fakeEncryptionService.encrypt(raw).getOrThrow())
        storageService.updateLifecycleState("vm-verified", VaultFileLifecycleState.AVAILABLE)
        assertEquals(IntegrityVerificationState.VERIFIED, awaitVerifyState("vm-verified"))

        // 2. CORRUPTED (quarantined)
        metadataService.saveMetadata(BaseVaultItem(id = "vm-corrupt", title = "C", category = VaultCategoryType.IMAGES, checksum = sha))
        storageService.writeEncryptedPayload("vm-corrupt", fakeEncryptionService.encrypt(tampered).getOrThrow())
        storageService.updateLifecycleState("vm-corrupt", VaultFileLifecycleState.AVAILABLE)
        assertEquals(IntegrityVerificationState.CORRUPTED, awaitVerifyState("vm-corrupt"))
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageService.getLifecycleState("vm-corrupt"))

        // 3. CORRUPTED_QUARANTINE_FAILED (destination exists)
        metadataService.saveMetadata(BaseVaultItem(id = "vm-qfail", title = "QF", category = VaultCategoryType.IMAGES, checksum = sha))
        storageService.writeEncryptedPayload("vm-qfail", fakeEncryptionService.encrypt(tampered).getOrThrow())
        storageService.updateLifecycleState("vm-qfail", VaultFileLifecycleState.AVAILABLE)
        File(context.filesDir, "vault/quarantine/vm-qfail.enc").apply {
            parentFile?.mkdirs()
            writeText("EXISTING")
        }
        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, awaitVerifyState("vm-qfail"))
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState("vm-qfail"))

        // 4. UNVERIFIABLE (MD5 rejected)
        metadataService.saveMetadata(BaseVaultItem(id = "vm-md5", title = "M", category = VaultCategoryType.IMAGES, checksum = "d41d8cd98f00b204e9800998ecf8427e", checksumAlgorithm = "MD5"))
        storageService.writeEncryptedPayload("vm-md5", fakeEncryptionService.encrypt(raw).getOrThrow())
        assertEquals(IntegrityVerificationState.UNVERIFIABLE, awaitVerifyState("vm-md5"))

        // 5. FILE_UNAVAILABLE
        metadataService.saveMetadata(BaseVaultItem(id = "vm-missing", title = "Miss", category = VaultCategoryType.IMAGES, checksum = sha))
        assertEquals(IntegrityVerificationState.FILE_UNAVAILABLE, awaitVerifyState("vm-missing"))

        // 6. VERIFICATION_FAILED (decryption failure)
        fakeEncryptionService.failDecrypt = true
        assertEquals(IntegrityVerificationState.VERIFICATION_FAILED, awaitVerifyState("vm-verified"))
    }

    @Test
    fun `SecureImageViewer renders distinct banner for every IntegrityVerificationState including quarantine failure`() {
        val sampleItem = VaultItemPayload.Image(
            metadata = BaseVaultItem(
                id = "ui-img-1",
                title = "Sample",
                category = VaultCategoryType.IMAGES,
                checksum = "a".repeat(64)
            ),
            width = 100,
            height = 100,
            mimeType = "image/png"
        )
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        var currentState: IntegrityVerificationState? = null

        val expectations = listOf(
            IntegrityVerificationState.VERIFIED to "Integrity Verified: SHA-256 checksum matches vault record.",
            IntegrityVerificationState.CORRUPTED to "Integrity Violation: Payload hash mismatch detected and file quarantined.",
            IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED to "Integrity Violation: Payload hash mismatch detected, but quarantine failed (file was not moved).",
            IntegrityVerificationState.UNVERIFIABLE to "Integrity Unverifiable: Missing or invalid checksum metadata.",
            IntegrityVerificationState.VERIFICATION_FAILED to "Verification Failed: Unable to decrypt or read payload.",
            IntegrityVerificationState.FILE_UNAVAILABLE to "File Unavailable: Encrypted payload file was not found."
        )

        val stateHolder = mutableStateOf<Pair<String, IntegrityVerificationState?>?>(null)

        composeTestRule.setContent {
            AndroidHelperTheme {
                SecureImageViewer(
                    item = sampleItem,
                    decryptedBitmap = bitmap,
                    isLoading = false,
                    errorMessage = null,
                    integrityCheckState = stateHolder.value,
                    onVerifyIntegrity = { id ->
                        stateHolder.value = Pair(id, currentState)
                    },
                    onClose = {},
                    onNavigateNext = {},
                    onNavigatePrevious = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("viewer_info_button").performClick()
        composeTestRule.waitForIdle()

        for ((state, expectedMessage) in expectations) {
            currentState = state
            composeTestRule.onNodeWithText("Verify Payload Integrity (SHA-256)").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("integrity_status_banner").assertIsDisplayed()
            composeTestRule.onNode(
                hasAnyAncestor(hasTestTag("integrity_status_banner")) and hasText(expectedMessage)
            ).assertIsDisplayed()
        }
    }
}

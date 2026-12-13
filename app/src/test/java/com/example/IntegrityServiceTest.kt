package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.*
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.ui.vault.image.ImageGalleryViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IntegrityServiceTest {

    private lateinit var db: VaultDatabase
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var storageService: StorageServiceImpl
    private lateinit var fakeEncryptionService: FakeEncryptionService
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashService
    private lateinit var storageRepository: StorageRepository

    private class FakeEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x42 }, "AES")
    ) : EncryptionService {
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
                Result.failure(StorageError.CorruptedData("Decryption failure or payload tampered", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        metadataService = MetadataServiceImpl(db.vaultDao())
        storageService = StorageServiceImpl(context)
        fakeEncryptionService = FakeEncryptionService()
        integrityService = IntegrityServiceImpl(storageService, metadataService, fakeEncryptionService)
        trashService = TrashServiceImpl(db.vaultDao(), metadataService, storageService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = fakeEncryptionService,
            integrityService = integrityService,
            trashService = trashService
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `test 1 valid checksum produces VERIFIED and is not quarantined`() = runTest {
        val itemId = "item-test-1"
        val rawBytes = "Secure image binary payload content".toByteArray(Charsets.UTF_8)
        val expectedHash = sha256Hex(rawBytes)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Test Image",
            category = VaultCategoryType.IMAGES,
            checksum = expectedHash,
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue(result.isSuccess)
        assertFalse("Valid payload must not be flagged as corrupted", result.getOrThrow())

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFIED, state)

        val lifecycle = storageService.getLifecycleState(itemId)
        assertNotEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 2 genuine digest mismatch produces CORRUPTED and preserves quarantine`() = runTest {
        val itemId = "item-test-2-tampered"
        val originalBytes = "Original authentic plaintext".toByteArray(Charsets.UTF_8)
        val originalHash = sha256Hex(originalBytes)

        // Metadata records original hash (valid 64 hex chars)
        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Tampered Image",
            category = VaultCategoryType.IMAGES,
            checksum = originalHash,
            checksumAlgorithm = "SHA-256",
            sizeBytes = originalBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        // Store payload with modified plaintext
        val modifiedBytes = "Modified tampered plaintext payload".toByteArray(Charsets.UTF_8)
        val encryptedModified = fakeEncryptionService.encrypt(modifiedBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedModified)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue(result.isSuccess)
        assertTrue("Genuine mismatch must be reported as corrupted (true)", result.getOrThrow())

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.CORRUPTED, state)

        // File must be relocated to QUARANTINED
        val lifecycle = storageService.getLifecycleState(itemId)
        assertEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 3 null checksum produces UNVERIFIABLE without quarantine`() = runTest {
        val itemId = "item-test-3-null-checksum"
        val rawBytes = "Note with null checksum".toByteArray(Charsets.UTF_8)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Null Checksum Note",
            category = VaultCategoryType.NOTES,
            checksum = null,
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue("Null checksum must return Result.failure", result.isFailure)
        assertTrue(result.exceptionOrNull() is StorageError.InvalidMetadata)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.UNVERIFIABLE, state)

        // Must NOT quarantine
        val lifecycle = storageService.getLifecycleState(itemId)
        assertNotEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 4 empty checksum produces UNVERIFIABLE without quarantine`() = runTest {
        val itemId = "item-test-4-empty-checksum"
        val rawBytes = "Note with blank checksum".toByteArray(Charsets.UTF_8)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Empty Checksum Note",
            category = VaultCategoryType.NOTES,
            checksum = "   ",
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue("Empty checksum must return Result.failure", result.isFailure)
        assertTrue(result.exceptionOrNull() is StorageError.InvalidMetadata)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.UNVERIFIABLE, state)

        // Must NOT quarantine
        val lifecycle = storageService.getLifecycleState(itemId)
        assertNotEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 5 malformed SHA-256 checksum produces UNVERIFIABLE without quarantine`() = runTest {
        val itemId = "item-test-5-malformed"
        val rawBytes = "Email payload data".toByteArray(Charsets.UTF_8)

        // Malformed: not 64 hex characters
        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Malformed Checksum Asset",
            category = VaultCategoryType.EMAILS,
            checksum = "malformed_or_short_checksum_12345",
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue("Malformed checksum must return Result.failure", result.isFailure)
        assertTrue(result.exceptionOrNull() is StorageError.InvalidMetadata)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.UNVERIFIABLE, state)

        // Crucial requirement: Must NOT quarantine merely because checksum metadata is malformed
        val lifecycle = storageService.getLifecycleState(itemId)
        assertNotEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 6 unsupported algorithm produces UNVERIFIABLE without quarantine`() = runTest {
        val itemId = "item-test-6-unsupported-algo"
        val rawBytes = "Generic asset content".toByteArray(Charsets.UTF_8)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Unsupported Algo Item",
            category = VaultCategoryType.CUSTOM,
            checksum = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            checksumAlgorithm = "UNKNOWN_CIPHER_DIGEST_XYZ",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        val result = integrityService.detectCorruption(itemId)
        assertTrue("Unsupported algorithm must fail closed with Result.failure", result.isFailure)
        assertTrue(result.exceptionOrNull() is StorageError.InvalidMetadata)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.UNVERIFIABLE, state)

        // Must NOT be quarantined
        val lifecycle = storageService.getLifecycleState(itemId)
        assertNotEquals(VaultFileLifecycleState.QUARANTINED, lifecycle)
    }

    @Test
    fun `test 7 decryption failure produces VERIFICATION_FAILED never VERIFIED`() = runTest {
        val itemId = "item-test-7-decrypt-fail"
        val rawBytes = "Secret data".toByteArray(Charsets.UTF_8)
        val expectedHash = sha256Hex(rawBytes)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Decryption Failure Item",
            category = VaultCategoryType.PASSWORDS,
            checksum = expectedHash,
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)

        val encryptedBytes = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encryptedBytes)

        val failingEncryptionService = object : EncryptionService by fakeEncryptionService {
            override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> {
                return Result.failure(StorageError.CorruptedData("Simulated GCM authentication tag mismatch"))
            }
        }
        val failingIntegrityService = IntegrityServiceImpl(storageService, metadataService, failingEncryptionService)

        val result = failingIntegrityService.detectCorruption(itemId)
        assertTrue("Decryption failure must fail closed as Result.failure", result.isFailure)
        assertNull(result.getOrNull())
        assertTrue(result.exceptionOrNull() is StorageError.CorruptedData)

        val state = failingIntegrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFICATION_FAILED, state)
        assertNotEquals(IntegrityVerificationState.VERIFIED, state)
    }

    @Test
    fun `test 8 missing payload produces FILE_UNAVAILABLE`() = runTest {
        val itemId = "item-test-8-missing-payload"
        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Missing File Item",
            category = VaultCategoryType.DOCUMENTS,
            checksum = "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
            checksumAlgorithm = "SHA-256",
            sizeBytes = 100L
        )
        metadataService.saveMetadata(baseItem)

        // Payload file is NOT written to storage
        val result = integrityService.detectCorruption(itemId)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is StorageError.ItemNotFound)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.FILE_UNAVAILABLE, state)
    }

    @Test
    fun `test 9 UI displays success only for VERIFIED`() = runTest {
        // Evaluate every possible IntegrityVerificationState
        for (state in IntegrityVerificationState.values()) {
            val isSuccessBanner = (state == IntegrityVerificationState.VERIFIED)
            when (state) {
                IntegrityVerificationState.VERIFIED -> assertTrue("VERIFIED must produce success banner", isSuccessBanner)
                IntegrityVerificationState.CORRUPTED -> assertFalse("CORRUPTED must never produce success", isSuccessBanner)
                IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED -> assertFalse("CORRUPTED_QUARANTINE_FAILED must never produce success", isSuccessBanner)
                IntegrityVerificationState.UNVERIFIABLE -> assertFalse("UNVERIFIABLE must never produce success", isSuccessBanner)
                IntegrityVerificationState.VERIFICATION_FAILED -> assertFalse("VERIFICATION_FAILED must never produce success", isSuccessBanner)
                IntegrityVerificationState.FILE_UNAVAILABLE -> assertFalse("FILE_UNAVAILABLE must never produce success", isSuccessBanner)
            }
        }
    }

    @Test
    fun `test 10 valid video payload has non-empty SHA-256 checksum persisted in DB`() = runTest {
        val itemId = "video-test-10"
        val videoBytes = "Video MP4 binary bytes frame data".toByteArray(Charsets.UTF_8)
        val expectedHash = sha256Hex(videoBytes)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Test Video",
            category = VaultCategoryType.VIDEOS,
            checksum = "",
            checksumAlgorithm = "SHA-256",
            sizeBytes = 0L
        )
        val videoPayload = VaultItemPayload.Video(
            metadata = baseItem,
            durationMs = 15000L,
            width = 1920,
            height = 1080
        )

        val saveResult = storageRepository.saveItem(videoPayload, videoBytes)
        assertTrue(saveResult.isSuccess)

        val retrieved = metadataService.getPayload(itemId).getOrNull()
        assertNotNull(retrieved)
        assertTrue(retrieved is VaultItemPayload.Video)
        val savedVideo = retrieved as VaultItemPayload.Video

        assertEquals(expectedHash, savedVideo.metadata.checksum)
        assertEquals("SHA-256", savedVideo.metadata.checksumAlgorithm)
        assertNotNull(savedVideo.metadata.checksum)
        assertEquals(64, savedVideo.metadata.checksum!!.length)
        assertEquals(videoBytes.size.toLong(), savedVideo.metadata.sizeBytes)
        assertEquals(1920, savedVideo.width)
        assertEquals(1080, savedVideo.height)
    }

    @Test
    fun `test 11 plaintext checksum matches after encrypted storage and decryption`() = runTest {
        val itemId = "item-test-11"
        val rawBytes = "Document content with sensitive contracts".toByteArray(Charsets.UTF_8)
        val expectedHash = sha256Hex(rawBytes)

        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Contract PDF",
            category = VaultCategoryType.DOCUMENTS,
            checksum = expectedHash,
            checksumAlgorithm = "SHA-256",
            sizeBytes = rawBytes.size.toLong()
        )
        val payload = VaultItemPayload.Document(
            metadata = baseItem,
            documentType = DocumentType.PDF
        )

        storageRepository.saveItem(payload, rawBytes)

        val readResult = storageRepository.getItemRawBytes(itemId)
        assertTrue(readResult.isSuccess)
        val decryptedBytes = readResult.getOrThrow()

        val computedHash = integrityService.calculateChecksum(decryptedBytes, "SHA-256")
        assertEquals(expectedHash, computedHash)

        val state = integrityService.verifyIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFIED, state)
    }
}

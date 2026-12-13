package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.QuarantineResult
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuarantineConcurrencyAndConsistencyTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var storageServiceA: StorageServiceImpl
    private lateinit var storageServiceB: StorageServiceImpl
    private lateinit var encryptionService: TestEncryptionService

    private class TestEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { 0x37 }, "AES")
    ) : EncryptionService {
        var onDecryptEntered: CompletableDeferred<Unit>? = null
        var onDecryptProceed: CompletableDeferred<Unit>? = null
        var lastDecryptedBuffer: ByteArray? = null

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
            onDecryptEntered?.complete(Unit)
            onDecryptProceed?.await()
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
                val decrypted = cipher.doFinal(cipherOnly)
                lastDecryptedBuffer = decrypted
                Result.success(decrypted)
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Decryption failure", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "vault").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        metadataService = MetadataServiceImpl(db.vaultDao())
        storageServiceA = StorageServiceImpl(context)
        storageServiceB = StorageServiceImpl(context)
        encryptionService = TestEncryptionService()
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "vault").deleteRecursively()
    }

    @Test
    fun `two StorageServiceImpl instances share lifecycle state and serialize concurrent operations cleanly`() = runBlocking {
        val itemId = "shared-vault-item-1"
        val initialPlain = "Initial payload bytes".toByteArray(Charsets.UTF_8)
        val initialEnc = encryptionService.encrypt(initialPlain).getOrThrow()

        assertTrue(storageServiceA.writeEncryptedPayload(itemId, initialEnc).isSuccess)
        assertEquals(VaultFileLifecycleState.ENCRYPTED, storageServiceB.getLifecycleState(itemId))

        assertTrue(storageServiceB.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).isSuccess)
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceA.getLifecycleState(itemId))

        val integrityA = IntegrityServiceImpl(storageServiceA, metadataService, encryptionService)
        val integrityB = IntegrityServiceImpl(storageServiceB, metadataService, encryptionService)
        metadataService.saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Shared Item",
                category = VaultCategoryType.DOCUMENTS,
                checksum = sha256Hex("Expected different content".toByteArray(Charsets.UTF_8)),
                checksumAlgorithm = "SHA-256",
                sizeBytes = initialPlain.size.toLong()
            )
        )

        // Run ordinary concurrent reads and integrity checks from both instances on Dispatchers.IO
        val results = coroutineScope {
            val readers = (1..4).map {
                async(Dispatchers.IO) { storageServiceB.readEncryptedPayload(itemId) }
            }
            val checkA = async(Dispatchers.IO) { integrityA.checkIntegrity(itemId) }
            val checkB = async(Dispatchers.IO) { integrityB.checkIntegrity(itemId) }
            readers.awaitAll()
            listOf(checkA.await(), checkB.await())
        }

        assertTrue(results.all { it.state == IntegrityVerificationState.CORRUPTED })
        assertTrue(results.all { it.quarantineResult == QuarantineResult.QUARANTINED })
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageServiceA.getLifecycleState(itemId))
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageServiceB.getLifecycleState(itemId))
        assertTrue(File(context.filesDir, "vault/quarantine/$itemId.enc").exists())
        assertFalse(File(context.filesDir, "vault/temp/$itemId.enc").exists())
    }

    @Test
    fun `concurrent trash vs quarantine across instances serializes cleanly with disk state`() = runBlocking {
        val itemId = "concurrent-trash-vs-quarantine"
        val expectedPlain = "Original valid content".toByteArray(Charsets.UTF_8)
        val tamperedPlain = "Tampered content".toByteArray(Charsets.UTF_8)
        metadataService.saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Race Item",
                category = VaultCategoryType.IMAGES,
                checksum = sha256Hex(expectedPlain),
                checksumAlgorithm = "SHA-256",
                sizeBytes = expectedPlain.size.toLong()
            )
        )
        storageServiceA.writeEncryptedPayload(itemId, encryptionService.encrypt(tamperedPlain).getOrThrow()).getOrThrow()
        storageServiceA.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val integrityB = IntegrityServiceImpl(storageServiceB, metadataService, encryptionService)

        val (trashResult, integrityResult) = coroutineScope {
            val trashJob = async(Dispatchers.IO) {
                storageServiceA.updateLifecycleState(itemId, VaultFileLifecycleState.TRASHED)
            }
            val quarantineJob = async(Dispatchers.IO) {
                integrityB.checkIntegrity(itemId)
            }
            Pair(trashJob.await(), quarantineJob.await())
        }

        val stateA = storageServiceA.getLifecycleState(itemId)
        val stateB = storageServiceB.getLifecycleState(itemId)
        assertEquals(stateA, stateB)

        val inTrash = File(context.filesDir, "vault/trash/$itemId.enc").exists()
        val inQuarantine = File(context.filesDir, "vault/quarantine/$itemId.enc").exists()
        assertTrue("Exactly one terminal destination must hold the file", inTrash.xor(inQuarantine))

        if (inQuarantine) {
            assertEquals(VaultFileLifecycleState.QUARANTINED, stateA)
            assertEquals(IntegrityVerificationState.CORRUPTED, integrityResult.state)
            assertTrue(trashResult.isFailure)
        } else {
            assertEquals(VaultFileLifecycleState.TRASHED, stateA)
            assertTrue(trashResult.isSuccess)
            assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, integrityResult.state)
            assertEquals(QuarantineResult.FAILED, integrityResult.quarantineResult)
        }
    }

    @Test
    fun `stale verification cannot quarantine a newer replaced payload and reports explicit non-success`() = runBlocking {
        val itemId = "stale-vs-replaced-payload"
        val originalValidBytes = "Valid v2 payload content".toByteArray(Charsets.UTF_8)
        val expectedHashV1 = sha256Hex("Old expected digest v1".toByteArray(Charsets.UTF_8))
        val staleBadBytesV1 = "Stale corrupted bytes v1".toByteArray(Charsets.UTF_8)

        metadataService.saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Replaceable Item",
                category = VaultCategoryType.DOCUMENTS,
                checksum = expectedHashV1,
                checksumAlgorithm = "SHA-256",
                sizeBytes = staleBadBytesV1.size.toLong()
            )
        )
        storageServiceA.writeEncryptedPayload(itemId, encryptionService.encrypt(staleBadBytesV1).getOrThrow()).getOrThrow()
        storageServiceA.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        // Pause verification mid-decrypt while another StorageServiceImpl replaces the payload with a valid v2 item
        val decryptEntered = CompletableDeferred<Unit>()
        val decryptProceed = CompletableDeferred<Unit>()
        encryptionService.onDecryptEntered = decryptEntered
        encryptionService.onDecryptProceed = decryptProceed

        val integrityA = IntegrityServiceImpl(storageServiceA, metadataService, encryptionService)
        val verifyJob = coroutineScope {
            val deferredCheck = async(Dispatchers.IO) { integrityA.checkIntegrity(itemId) }
            decryptEntered.await()

            // Concurrent normal save via second StorageServiceImpl instance replaces payload with valid v2
            val repoEncryption = TestEncryptionService()
            val repoIntegrity = IntegrityServiceImpl(storageServiceB, metadataService, repoEncryption)
            val trashB = TrashServiceImpl(db.vaultDao(), metadataService, storageServiceB)
            val repoB = StorageRepositoryImpl(metadataService, storageServiceB, repoEncryption, repoIntegrity, trashB)

            val replacement = VaultItemPayload.Generic(
                metadata = BaseVaultItem(
                    id = itemId,
                    title = "Replaceable Item",
                    category = VaultCategoryType.DOCUMENTS,
                    checksumAlgorithm = "SHA-256"
                )
            )
            assertTrue(repoB.saveItem(replacement, originalValidBytes).isSuccess)

            decryptProceed.complete(Unit)
            deferredCheck.await()
        }

        // Stale verification must NOT quarantine the newer v2 payload
        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, verifyJob.state)
        assertEquals(QuarantineResult.FAILED, verifyJob.quarantineResult)
        assertNotNull(verifyJob.quarantineError)
        assertTrue(
            "Decrypted buffer must still be zero-wiped",
            encryptionService.lastDecryptedBuffer?.all { it == 0.toByte() } == true
        )

        // Newer v2 payload remains intact in vault/temp and verifies cleanly afterward
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceA.getLifecycleState(itemId))
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceB.getLifecycleState(itemId))
        assertTrue(File(context.filesDir, "vault/temp/$itemId.enc").exists())
        assertFalse(File(context.filesDir, "vault/quarantine/$itemId.enc").exists())

        encryptionService.onDecryptEntered = null
        encryptionService.onDecryptProceed = null
        val recheck = integrityA.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFIED, recheck.state)
        assertFalse(recheck.digestMismatchDetected)
    }

    @Test
    fun `quarantine destination collision refuses overwrite across shared instances and preserves both files`() = runBlocking {
        val itemId = "collision-shared-instances"
        val tampered = "Corrupted candidate".toByteArray(Charsets.UTF_8)
        val expectedHash = sha256Hex("Authentic".toByteArray(Charsets.UTF_8))

        metadataService.saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Collision Item",
                category = VaultCategoryType.NOTES,
                checksum = expectedHash,
                checksumAlgorithm = "SHA-256",
                sizeBytes = tampered.size.toLong()
            )
        )
        val encryptedSource = encryptionService.encrypt(tampered).getOrThrow()
        storageServiceA.writeEncryptedPayload(itemId, encryptedSource).getOrThrow()
        storageServiceA.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val sentinelBytes = "EXISTING_QUARANTINE_SENTINEL".toByteArray(Charsets.UTF_8)
        val quarantineDest = File(context.filesDir, "vault/quarantine/$itemId.enc").apply {
            parentFile?.mkdirs()
            writeBytes(sentinelBytes)
        }

        val integrityB = IntegrityServiceImpl(storageServiceB, metadataService, encryptionService)
        val outcome = integrityB.checkIntegrity(itemId)

        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, outcome.state)
        assertEquals(QuarantineResult.FAILED, outcome.quarantineResult)
        assertNotNull(outcome.quarantineError)
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceA.getLifecycleState(itemId))
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceB.getLifecycleState(itemId))
        assertArrayEquals(sentinelBytes, quarantineDest.readBytes())
        assertArrayEquals(encryptedSource, File(context.filesDir, "vault/temp/$itemId.enc").readBytes())
    }

    @Test
    fun `hash computation failure produces VERIFICATION_FAILED instead of digest mismatch and wipes plaintext`() = runBlocking {
        val itemId = "hash-compute-failure"
        val raw = "Sensitive plaintext payload".toByteArray(Charsets.UTF_8)
        val validHash = sha256Hex(raw)

        metadataService.saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Hash Error Item",
                category = VaultCategoryType.PASSWORDS,
                checksum = validHash,
                checksumAlgorithm = "SHA-256",
                sizeBytes = raw.size.toLong()
            )
        )
        storageServiceA.writeEncryptedPayload(itemId, encryptionService.encrypt(raw).getOrThrow()).getOrThrow()
        storageServiceA.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val failingHashIntegrity = IntegrityServiceImpl(
            storageService = storageServiceA,
            metadataService = metadataService,
            encryptionService = encryptionService,
            digestProvider = { throw NoSuchAlgorithmException("Simulated SHA-256 provider failure") }
        )

        val outcome = failingHashIntegrity.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFICATION_FAILED, outcome.state)
        assertFalse("Hash computation failure must never set digestMismatchDetected", outcome.digestMismatchDetected)
        assertEquals(QuarantineResult.NOT_NEEDED, outcome.quarantineResult)
        assertTrue(outcome.failureError is StorageError.CorruptedData)

        val detectResult = failingHashIntegrity.detectCorruption(itemId)
        assertTrue(detectResult.isFailure)
        assertTrue(detectResult.exceptionOrNull() is StorageError.CorruptedData)

        assertTrue(
            "Decrypted plaintext buffer must be zero-wiped even on hash computation error",
            encryptionService.lastDecryptedBuffer?.all { it == 0.toByte() } == true
        )
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageServiceA.getLifecycleState(itemId))
        assertTrue(File(context.filesDir, "vault/temp/$itemId.enc").exists())
        assertFalse(File(context.filesDir, "vault/quarantine/$itemId.enc").exists())
    }
}

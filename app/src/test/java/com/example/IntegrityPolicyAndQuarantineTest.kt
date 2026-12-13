package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.*
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.QuarantineResult
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportServiceImpl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IntegrityPolicyAndQuarantineTest {

    private lateinit var context: Context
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
                Result.failure(StorageError.CorruptedData("Decryption failure or payload tampered", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    class SyntheticVideoContentProvider : ContentProvider() {
        companion object {
            const val AUTHORITY = "com.example.test.syntheticvideo"
            var videoFile: File? = null
            var displayName: String = "synthetic_clip.mp4"
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val file = videoFile ?: error("Synthetic video file not configured")
            val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            cursor.addRow(arrayOf(displayName, file.length()))
            return cursor
        }

        override fun getType(uri: Uri): String = "video/mp4"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = videoFile ?: error("Synthetic video file not configured")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private fun digestHex(data: ByteArray, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }

    private suspend fun storeEncryptedItem(
        itemId: String,
        rawBytes: ByteArray,
        checksum: String?,
        algorithm: String,
        category: VaultCategoryType = VaultCategoryType.DOCUMENTS
    ) {
        val baseItem = BaseVaultItem(
            id = itemId,
            title = "Synthetic $itemId",
            category = category,
            checksum = checksum,
            checksumAlgorithm = algorithm,
            sizeBytes = rawBytes.size.toLong()
        )
        metadataService.saveMetadata(baseItem)
        val encrypted = fakeEncryptionService.encrypt(rawBytes).getOrThrow()
        storageService.writeEncryptedPayload(itemId, encrypted).getOrThrow()
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "vault").deleteRecursively()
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
        File(context.filesDir, "vault").deleteRecursively()
        SyntheticVideoContentProvider.videoFile?.delete()
        SyntheticVideoContentProvider.videoFile = null
    }

    @Test
    fun `canonical whitespace-case SHA-256 and alias SHA256 verify and normalize`() = runTest {
        val raw = "Canonical and alias SHA-256 test bytes".toByteArray(Charsets.UTF_8)
        val sha256 = digestHex(raw, "SHA-256")

        storeEncryptedItem("item-canonical-ws", raw, "  $sha256 ", " sha-256 ")
        assertEquals(IntegrityVerificationState.VERIFIED, integrityService.verifyIntegrity("item-canonical-ws"))
        assertFalse(integrityService.detectCorruption("item-canonical-ws").getOrThrow())

        storeEncryptedItem("item-alias-sha256", raw, sha256.uppercase(Locale.ROOT), " sha256 ")
        val check = integrityService.checkIntegrity("item-alias-sha256")
        assertEquals(IntegrityVerificationState.VERIFIED, check.state)
        assertFalse(check.digestMismatchDetected)
        assertEquals(QuarantineResult.NOT_NEEDED, check.quarantineResult)
        assertTrue(
            "Plaintext buffer must be zero-wiped after validation",
            fakeEncryptionService.lastDecryptedBuffer?.all { it == 0.toByte() } == true
        )

        val repoPayload = VaultItemPayload.Generic(
            metadata = BaseVaultItem(
                id = "repo-alias-save",
                title = "Alias Repo Save",
                category = VaultCategoryType.CUSTOM,
                checksumAlgorithm = " sha256 "
            )
        )
        val saved = storageRepository.saveItem(repoPayload, raw)
        assertTrue(saved.isSuccess)
        assertEquals("SHA-256", saved.getOrThrow().checksumAlgorithm)
        assertEquals(sha256, saved.getOrThrow().checksum)
    }

    @Test
    fun `uppercase 64-char SHA-256 digest verifies cleanly`() = runTest {
        val raw = "Uppercase digest payload".toByteArray(Charsets.UTF_8)
        val upper = digestHex(raw, "SHA-256").uppercase(Locale.ROOT)
        storeEncryptedItem("item-upper-sha256", raw, upper, "SHA-256")

        val outcome = integrityService.checkIntegrity("item-upper-sha256")
        assertEquals(IntegrityVerificationState.VERIFIED, outcome.state)
        assertFalse(outcome.digestMismatchDetected)
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState("item-upper-sha256"))
    }

    @Test
    fun `wrong length and non-hex SHA-256 or SHA256 fail closed as UNVERIFIABLE without quarantine`() = runTest {
        val raw = "Malformed length/hex test payload".toByteArray(Charsets.UTF_8)
        val valid = digestHex(raw, "SHA-256")

        val badCases = listOf(
            Triple("item-len-63", valid.dropLast(1), "SHA-256"),
            Triple("item-len-65", valid + "a", "SHA-256"),
            Triple("item-nonhex-64", valid.dropLast(1) + "g", "SHA-256"),
            Triple("item-alias-short", "abcd", "SHA256"),
            Triple("item-alias-nonhex", valid.dropLast(1) + "Z", "sha256")
        )

        for ((id, badChecksum, algo) in badCases) {
            storeEncryptedItem(id, raw, badChecksum, algo)
            val outcome = integrityService.checkIntegrity(id)
            assertEquals("Expected UNVERIFIABLE for $id", IntegrityVerificationState.UNVERIFIABLE, outcome.state)
            assertFalse(outcome.digestMismatchDetected)
            assertEquals(QuarantineResult.NOT_NEEDED, outcome.quarantineResult)
            assertTrue(outcome.failureError is StorageError.InvalidMetadata)

            val detect = integrityService.detectCorruption(id)
            assertTrue(detect.isFailure)
            assertTrue(detect.exceptionOrNull() is StorageError.InvalidMetadata)
            assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(id))
            assertFalse(File(context.filesDir, "vault/quarantine/$id.enc").exists())
            assertTrue(File(context.filesDir, "vault/temp/$id.enc").exists())
            assertEquals(badChecksum, metadataService.getMetadata(id).getOrNull()?.checksum)
        }
    }

    @Test
    fun `rejected algorithms MD5 SHA-1 and SHA-512 stay UNVERIFIABLE and cannot generate repository digests`() = runTest {
        val raw = "Historic digest algorithm payload".toByteArray(Charsets.UTF_8)
        val cases = listOf(
            Triple("item-md5-valid", digestHex(raw, "MD5"), "MD5"),
            Triple("item-md5-bad", "abcd", "md5"),
            Triple("item-sha1-valid", digestHex(raw, "SHA-1"), "SHA-1"),
            Triple("item-sha1-alias", digestHex(raw, "SHA-1"), "SHA1"),
            Triple("item-sha512-valid", digestHex(raw, "SHA-512"), "SHA-512"),
            Triple("item-sha512-bad", "abcd", "SHA-512")
        )

        for ((id, checksum, algo) in cases) {
            storeEncryptedItem(id, raw, checksum, algo)
            val outcome = integrityService.checkIntegrity(id)
            assertEquals("Rejected algorithm $algo must be UNVERIFIABLE", IntegrityVerificationState.UNVERIFIABLE, outcome.state)
            assertFalse(outcome.digestMismatchDetected)
            assertEquals(QuarantineResult.NOT_NEEDED, outcome.quarantineResult)
            assertTrue(integrityService.detectCorruption(id).exceptionOrNull() is StorageError.InvalidMetadata)
            assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(id))
            assertFalse(File(context.filesDir, "vault/quarantine/$id.enc").exists())
            assertEquals(algo, metadataService.getMetadata(id).getOrNull()?.checksumAlgorithm)
        }

        // Direct calculateChecksum & repository generation reject non-SHA-256 algorithms
        assertThrows(NoSuchAlgorithmException::class.java) {
            integrityService.calculateChecksum(raw, "MD5")
        }
        assertThrows(NoSuchAlgorithmException::class.java) {
            integrityService.calculateChecksum(raw, "SHA-1")
        }

        val rejectedSave = storageRepository.saveItem(
            VaultItemPayload.Generic(
                metadata = BaseVaultItem(
                    id = "repo-md5-rejected",
                    title = "Rejected MD5 Save",
                    category = VaultCategoryType.CUSTOM,
                    checksumAlgorithm = "MD5"
                )
            ),
            raw
        )
        assertTrue(rejectedSave.isFailure)
        assertTrue(rejectedSave.exceptionOrNull() is StorageError.InvalidMetadata)
        assertFalse(storageService.exists("repo-md5-rejected"))
        assertNull(metadataService.getMetadata("repo-md5-rejected").getOrNull())
    }

    @Test
    fun `genuine mismatch from AVAILABLE and RESTORED quarantines file and separates mismatch from quarantine success`() = runTest {
        val itemId = "item-restored-corrupt"
        val original = "Original payload bytes".toByteArray(Charsets.UTF_8)
        val tampered = "Tampered payload bytes".toByteArray(Charsets.UTF_8)
        val originalHash = digestHex(original, "SHA-256")

        storeEncryptedItem(itemId, tampered, originalHash, "SHA-256")

        // First quarantine from AVAILABLE
        val firstCheck = integrityService.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.CORRUPTED, firstCheck.state)
        assertTrue(firstCheck.digestMismatchDetected)
        assertEquals(QuarantineResult.QUARANTINED, firstCheck.quarantineResult)
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageService.getLifecycleState(itemId))
        assertTrue(File(context.filesDir, "vault/quarantine/$itemId.enc").exists())
        assertFalse(File(context.filesDir, "vault/temp/$itemId.enc").exists())

        // Restore via attemptRecovery -> RESTORED, then re-verify corruption still quarantines cleanly
        assertTrue(integrityService.attemptRecovery(itemId).getOrThrow())
        assertEquals(VaultFileLifecycleState.RESTORED, storageService.getLifecycleState(itemId))

        val secondCheck = integrityService.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.CORRUPTED, secondCheck.state)
        assertTrue(secondCheck.digestMismatchDetected)
        assertEquals(QuarantineResult.QUARANTINED, secondCheck.quarantineResult)
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageService.getLifecycleState(itemId))

        // Also verify item restored from Trash (RESTORED) can be quarantined on mismatch
        val trashRestoredId = "item-trash-restored-corrupt"
        storeEncryptedItem(trashRestoredId, tampered, originalHash, "SHA-256")
        assertTrue(trashService.moveToTrash(trashRestoredId).isSuccess)
        assertTrue(trashService.restoreFromTrash(trashRestoredId).isSuccess)
        assertEquals(VaultFileLifecycleState.RESTORED, storageService.getLifecycleState(trashRestoredId))

        val trashRestoredCheck = integrityService.checkIntegrity(trashRestoredId)
        assertEquals(IntegrityVerificationState.CORRUPTED, trashRestoredCheck.state)
        assertEquals(QuarantineResult.QUARANTINED, trashRestoredCheck.quarantineResult)
        assertEquals(VaultFileLifecycleState.QUARANTINED, storageService.getLifecycleState(trashRestoredId))
        assertTrue(File(context.filesDir, "vault/quarantine/$trashRestoredId.enc").exists())
    }

    @Test
    fun `quarantine destination collision refuses overwrite keeps prior state and reports failure separately`() = runTest {
        val itemId = "item-quarantine-collision"
        val expectedBytes = "Authentic bytes".toByteArray(Charsets.UTF_8)
        val tamperedBytes = "Tampered bytes".toByteArray(Charsets.UTF_8)
        storeEncryptedItem(itemId, tamperedBytes, digestHex(expectedBytes, "SHA-256"), "SHA-256")

        // Pre-populate quarantine destination to simulate collision
        val quarantineDest = File(context.filesDir, "vault/quarantine/$itemId.enc")
        quarantineDest.parentFile?.mkdirs()
        val sentinel = "PREEXISTING_SENTINEL_DO_NOT_OVERWRITE".toByteArray(Charsets.UTF_8)
        quarantineDest.writeBytes(sentinel)

        val check = integrityService.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, check.state)
        assertTrue("Verified digest mismatch must still be reported", check.digestMismatchDetected)
        assertEquals(QuarantineResult.FAILED, check.quarantineResult)
        assertNotNull(check.quarantineError)
        assertTrue(
            "Plaintext buffer must still be zero-wiped when quarantine fails",
            fakeEncryptionService.lastDecryptedBuffer?.all { it == 0.toByte() } == true
        )

        val detectResult = integrityService.detectCorruption(itemId)
        assertTrue("detectCorruption must not return success(true) when quarantine failed", detectResult.isFailure)
        assertTrue(detectResult.exceptionOrNull() is StorageError.IntegrityFailure)

        // Prior lifecycle state & source/destination files remain intact
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(itemId))
        assertArrayEquals(sentinel, quarantineDest.readBytes())
        assertTrue(File(context.filesDir, "vault/temp/$itemId.enc").exists())
    }

    @Test
    fun `quarantine directory blocked or illegal state transition preserves prior state and reports failure`() = runTest {
        // Case 1: quarantine directory replaced with regular file (move failure)
        val blockedId = "item-quarantine-dir-blocked"
        val expectedBytes = "Expected".toByteArray(Charsets.UTF_8)
        val tamperedBytes = "Tampered".toByteArray(Charsets.UTF_8)
        storeEncryptedItem(blockedId, tamperedBytes, digestHex(expectedBytes, "SHA-256"), "SHA-256")

        val quarantineDir = File(context.filesDir, "vault/quarantine")
        assertTrue(quarantineDir.deleteRecursively())
        assertTrue(quarantineDir.createNewFile()) // regular file blocks moving into quarantine/

        val blockedCheck = integrityService.checkIntegrity(blockedId)
        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, blockedCheck.state)
        assertTrue(blockedCheck.digestMismatchDetected)
        assertEquals(QuarantineResult.FAILED, blockedCheck.quarantineResult)
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(blockedId))
        assertTrue(File(context.filesDir, "vault/temp/$blockedId.enc").exists())

        // Restore quarantine dir for Case 2: illegal transition (TRASHED -> QUARANTINED)
        assertTrue(quarantineDir.delete())
        assertTrue(quarantineDir.mkdirs())
        val trashedId = "item-trashed-corrupt"
        storeEncryptedItem(trashedId, tamperedBytes, digestHex(expectedBytes, "SHA-256"), "SHA-256")
        assertTrue(trashService.moveToTrash(trashedId).isSuccess)
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(trashedId))

        val trashedCheck = integrityService.checkIntegrity(trashedId)
        assertEquals(IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED, trashedCheck.state)
        assertTrue(trashedCheck.digestMismatchDetected)
        assertEquals(QuarantineResult.FAILED, trashedCheck.quarantineResult)
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(trashedId))
        assertTrue(File(context.filesDir, "vault/trash/$trashedId.enc").exists())
        assertFalse(File(context.filesDir, "vault/quarantine/$trashedId.enc").exists())
    }

    @Test
    fun `direct VideoImportServiceImpl importVideoFromUri persists valid SHA-256 checksum and passes verifyIntegrity`() = runTest {
        val providerInfo = ProviderInfo().apply {
            authority = SyntheticVideoContentProvider.AUTHORITY
        }
        Robolectric.buildContentProvider(SyntheticVideoContentProvider::class.java).create(providerInfo)

        // Synthetic MP4 bytes with valid 'ftypisom' box header
        val mp4Bytes = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte(),
            0x01, 0x02, 0x03, 0x04
        )
        val tempMp4 = File.createTempFile("synthetic_video", ".mp4", context.cacheDir)
        tempMp4.writeBytes(mp4Bytes)
        SyntheticVideoContentProvider.videoFile = tempMp4
        SyntheticVideoContentProvider.displayName = "synthetic_video.mp4"

        val expectedSha256 = digestHex(mp4Bytes, "SHA-256")
        val videoImportService = VideoImportServiceImpl(
            encryptionService = fakeEncryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            thumbnailService = ThumbnailServiceImpl(context, fakeEncryptionService),
            auditLogService = AuditLogServiceImpl(db.auditLogDao())
        )

        val uri = Uri.parse("content://${SyntheticVideoContentProvider.AUTHORITY}/videos/1")
        val importResult = videoImportService.importVideoFromUri(context, uri, customTitle = "Synthetic Clip")
        assertTrue("Expected VideoImportResult.Success but got $importResult", importResult is VideoImportResult.Success)
        val importedPayload = (importResult as VideoImportResult.Success).itemPayload
        val itemId = importedPayload.metadata.id

        val persisted = metadataService.getPayload(itemId).getOrNull() as? VaultItemPayload.Video
        assertNotNull(persisted)
        assertEquals(expectedSha256, persisted!!.metadata.checksum)
        assertEquals("SHA-256", persisted.metadata.checksumAlgorithm)
        assertEquals(mp4Bytes.size.toLong(), persisted.metadata.sizeBytes)

        val verification = integrityService.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFIED, verification.state)
        assertFalse(verification.digestMismatchDetected)
    }
}

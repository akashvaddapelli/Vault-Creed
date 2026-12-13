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
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.model.ExportDestination
import com.example.data.storage.model.ExportDestinationMode
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.video.ChunkedVideoCrypto
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportServiceImpl
import com.example.security.SessionManager
import com.example.ui.vault.video.SecureVaultDataSource
import com.example.ui.vault.video.SecureVaultDataSourceFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChunkedVideoCryptoTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var storageService: StorageServiceImpl
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var encryptionService: TrackingAesGcmEncryptionService
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var thumbnailService: ThumbnailServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var sessionManager: SessionManager

    /**
     * Real AES-256-GCM encryption service that binds AAD (`cipher.updateAAD`) and tracks every
     * decrypted chunk buffer & peak simultaneous non-zero buffer count for memory/zeroing checks.
     */
    private class TrackingAesGcmEncryptionService(
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    ) : EncryptionService {
        private val secureRandom = SecureRandom()
        val decryptedAadBuffers = Collections.synchronizedList(mutableListOf<ByteArray>())
        val decryptedChunkIndices = Collections.synchronizedList(mutableListOf<Int>())
        val legacyDecryptedBuffers = Collections.synchronizedList(mutableListOf<ByteArray>())
        @Volatile
        var maxLiveNonZeroAadBuffersObserved: Int = 0
            private set

        fun resetTracking() {
            decryptedAadBuffers.clear()
            decryptedChunkIndices.clear()
            legacyDecryptedBuffers.clear()
            maxLiveNonZeroAadBuffersObserved = 0
        }

        private fun countLiveNonZero(list: List<ByteArray>): Int {
            return synchronized(list) {
                list.count { buf -> buf.any { it != 0.toByte() } }
            }
        }

        private fun parseChunkIndexFromAad(aad: ByteArray): Int? {
            if (aad.size < ChunkedVideoCrypto.MAGIC_BYTES.size + 4) return null
            return ByteBuffer.wrap(aad, ChunkedVideoCrypto.MAGIC_BYTES.size, 4)
                .order(ByteOrder.BIG_ENDIAN)
                .int
        }

        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> =
            encryptWithAad(plaintext, ByteArray(0))

        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> {
            return decryptInternal(ciphertext, ByteArray(0), trackAad = false)
        }

        override suspend fun encryptWithAad(plaintext: ByteArray, associatedData: ByteArray): Result<ByteArray> {
            return try {
                val iv = ByteArray(ChunkedVideoCrypto.GCM_IV_SIZE_BYTES)
                secureRandom.nextBytes(iv)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                if (associatedData.isNotEmpty()) {
                    cipher.updateAAD(associatedData)
                }
                val ciphertext = cipher.doFinal(plaintext)
                val packed = ByteArray(iv.size + ciphertext.size)
                System.arraycopy(iv, 0, packed, 0, iv.size)
                System.arraycopy(ciphertext, 0, packed, iv.size, ciphertext.size)
                Result.success(packed)
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Encryption failed", e))
            }
        }

        override suspend fun decryptWithAad(ciphertext: ByteArray, associatedData: ByteArray): Result<ByteArray> {
            return decryptInternal(ciphertext, associatedData, trackAad = true)
        }

        private fun decryptInternal(
            ciphertext: ByteArray,
            associatedData: ByteArray,
            trackAad: Boolean
        ): Result<ByteArray> {
            return try {
                if (ciphertext.size < ChunkedVideoCrypto.CHUNK_CRYPTO_OVERHEAD_BYTES) {
                    return Result.failure(StorageError.CorruptedData("Ciphertext too short"))
                }
                val iv = ciphertext.copyOfRange(0, ChunkedVideoCrypto.GCM_IV_SIZE_BYTES)
                val cipherOnly = ciphertext.copyOfRange(ChunkedVideoCrypto.GCM_IV_SIZE_BYTES, ciphertext.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                if (associatedData.isNotEmpty()) {
                    cipher.updateAAD(associatedData)
                }
                val plaintext = cipher.doFinal(cipherOnly)
                if (trackAad) {
                    parseChunkIndexFromAad(associatedData)?.let { decryptedChunkIndices.add(it) }
                    decryptedAadBuffers.add(plaintext)
                    val liveCount = countLiveNonZero(decryptedAadBuffers)
                    if (liveCount > maxLiveNonZeroAadBuffersObserved) {
                        maxLiveNonZeroAadBuffersObserved = liveCount
                    }
                } else {
                    legacyDecryptedBuffers.add(plaintext)
                }
                Result.success(plaintext)
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("GCM authentication/decryption failed", e))
            }
        }

        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    class SyntheticLargeVideoProvider : ContentProvider() {
        companion object {
            const val AUTHORITY = "com.example.test.chunkedvideo"
            var videoFile: File? = null
            var displayName: String = "large_sample.mp4"
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val file = videoFile ?: error("Video file not configured")
            val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            cursor.addRow(arrayOf<Any>(displayName, file.length()))
            return cursor
        }

        override fun getType(uri: Uri): String = "video/mp4"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = videoFile ?: error("Video file not configured")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "vault_exports").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(db.vaultDao())
        encryptionService = TrackingAesGcmEncryptionService()
        integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        thumbnailService = ThumbnailServiceImpl(context, encryptionService)
        auditLogService = AuditLogServiceImpl(db.auditLogDao())
        sessionManager = SessionManager(SessionStorageServiceImpl()).apply {
            startApplicationSession()
            startVaultSession()
        }
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "vault_exports").deleteRecursively()
        SyntheticLargeVideoProvider.videoFile?.delete()
        SyntheticLargeVideoProvider.videoFile = null
    }

    private fun buildSyntheticMp4Bytes(totalSize: Int): ByteArray {
        val data = ByteArray(totalSize)
        val rng = java.util.Random(0x5EED_B13L)
        rng.nextBytes(data)
        // Put valid MP4 ftyp header at offset 0 so VideoImportServiceImpl accepts the container
        val ftypPrefix = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte()
        )
        System.arraycopy(ftypPrefix, 0, data, 0, ftypPrefix.size)
        return data
    }

    private fun readAllFromDataSource(ds: SecureVaultDataSource, dataSpec: DataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        ds.open(dataSpec)
        try {
            while (true) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
        } finally {
            ds.close()
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `round-trip of 3_5 MiB multi-chunk v2 file matches every byte and passes streaming import, integrity, and export`(): Unit = runBlocking {
        val providerInfo = ProviderInfo().apply { authority = SyntheticLargeVideoProvider.AUTHORITY }
        Robolectric.buildContentProvider(SyntheticLargeVideoProvider::class.java).create(providerInfo)

        val totalSize = 3 * 1024 * 1024 + 512 * 1024 // 3.5 MiB -> 4 chunks (3 x 1 MiB + 1 x 512 KiB)
        val originalBytes = buildSyntheticMp4Bytes(totalSize)
        val tempInput = File.createTempFile("chunked_3_5mb_", ".mp4", context.cacheDir).apply {
            writeBytes(originalBytes)
        }
        SyntheticLargeVideoProvider.videoFile = tempInput
        SyntheticLargeVideoProvider.displayName = "sample_3_5mb.mp4"

        val importService = VideoImportServiceImpl(
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            thumbnailService = thumbnailService,
            auditLogService = auditLogService
        )

        val uri = Uri.parse("content://${SyntheticLargeVideoProvider.AUTHORITY}/videos/large")
        val importResult = importService.importVideoFromUri(context, uri, customTitle = "Large Sample")
        assertTrue("Expected VideoImportResult.Success, got $importResult", importResult is VideoImportResult.Success)
        val itemId = (importResult as VideoImportResult.Success).itemPayload.metadata.id

        // Verify v2 header structure on disk
        val encFile = storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        assertTrue("Imported video must use v2 container format", ChunkedVideoCrypto.isV2File(encFile))
        val header = ChunkedVideoCrypto.readHeaderFromFile(encFile)
        assertEquals(ChunkedVideoCrypto.FORMAT_VERSION_V2, header.version)
        assertEquals(ChunkedVideoCrypto.DEFAULT_CHUNK_SIZE_BYTES, header.chunkSize)
        assertEquals(4, header.chunkCount)
        assertEquals(totalSize.toLong(), header.originalLength)

        // Read all bytes through SecureVaultDataSource and compare byte-for-byte
        encryptionService.resetTracking()
        val factory = SecureVaultDataSourceFactory(itemId, storageService, encryptionService, sessionManager)
        val ds = factory.createDataSource() as SecureVaultDataSource
        val streamedOut = readAllFromDataSource(
            ds,
            DataSpec.Builder().setUri(Uri.parse("vault://video/$itemId")).build()
        )
        assertArrayEquals("Streamed v2 playback bytes must match original 3.5 MiB payload", originalBytes, streamedOut)

        // Verify streaming integrity check & streaming export also work cleanly
        val integrityCheck = integrityService.checkIntegrity(itemId)
        assertEquals(IntegrityVerificationState.VERIFIED, integrityCheck.state)

        val exportPath = exportService.exportItem(
            itemId,
            ExportDestination(mode = ExportDestinationMode.TEMPORARY_CACHE)
        ).getOrThrow()
        assertEquals(sha256Hex(originalBytes), sha256Hex(File(exportPath).readBytes()))
    }

    @Test
    fun `seeking into a middle chunk reads exact slice without decrypting unrequested chunks`(): Unit = runBlocking {
        val totalSize = 3 * 1024 * 1024 + 512 * 1024 // 4 chunks
        val originalBytes = buildSyntheticMp4Bytes(totalSize)
        val itemId = "seek-middle-chunk-item"

        storageService.writeEncryptedPayloadStreaming(itemId) { tempFile ->
            ChunkedVideoCrypto.encryptStreamToFile(
                inputStream = originalBytes.inputStream(),
                outputFile = tempFile,
                fileId = itemId,
                encryptionService = encryptionService
            )
        }.getOrThrow()
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        encryptionService.resetTracking()
        val ds = SecureVaultDataSource(itemId, storageService, encryptionService, isAuthorized = { true })

        // Seek into middle of chunk 1 (1.5 MiB offset, read 64 KiB strictly within chunk 1)
        val seekPos = 1024L * 1024L + 512L * 1024L
        val readLen = 64 * 1024
        val slice = readAllFromDataSource(
            ds,
            DataSpec.Builder()
                .setUri(Uri.parse("vault://video/$itemId"))
                .setPosition(seekPos)
                .setLength(readLen.toLong())
                .build()
        )

        assertArrayEquals(
            "Seeked middle slice must match original bytes",
            originalBytes.copyOfRange(seekPos.toInt(), seekPos.toInt() + readLen),
            slice
        )
        assertEquals(
            "Seeking inside chunk 1 must decrypt ONLY chunk 1",
            listOf(1),
            encryptionService.decryptedChunkIndices.toList()
        )
    }

    @Test
    fun `tampered chunk, swapped chunk order, and mismatched fileId fail GCM authentication`(): Unit = runBlocking {
        val totalSize = 2 * 1024 * 1024 + 128 * 1024 // 3 chunks (chunks 0 and 1 are both 1 MiB)
        val originalBytes = buildSyntheticMp4Bytes(totalSize)

        suspend fun writeFreshV2Item(itemId: String): File {
            storageService.writeEncryptedPayloadStreaming(itemId) { tempFile ->
                ChunkedVideoCrypto.encryptStreamToFile(
                    inputStream = originalBytes.inputStream(),
                    outputFile = tempFile,
                    fileId = itemId,
                    encryptionService = encryptionService
                )
            }.getOrThrow()
            storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()
            return storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        }

        // 1) Tamper a single ciphertext byte in chunk 1
        val tamperedId = "tampered-chunk-item"
        val tamperedFile = writeFreshV2Item(tamperedId)
        val header = ChunkedVideoCrypto.readHeaderFromFile(tamperedFile)
        val chunk1CipherByteOffset = header.chunkFileOffset(1) + ChunkedVideoCrypto.GCM_IV_SIZE_BYTES + 100L
        RandomAccessFile(tamperedFile, "rw").use { raf ->
            raf.seek(chunk1CipherByteOffset)
            val originalByte = raf.readByte()
            raf.seek(chunk1CipherByteOffset)
            raf.writeByte(originalByte.toInt() xor 0xFF)
        }

        val tamperedDs = SecureVaultDataSource(tamperedId, storageService, encryptionService)
        tamperedDs.open(
            DataSpec.Builder()
                .setUri(Uri.parse("vault://video/$tamperedId"))
                .setPosition(header.chunkSize.toLong())
                .setLength(1024L)
                .build()
        )
        try {
            val buf = ByteArray(1024)
            assertThrows(IOException::class.java) {
                tamperedDs.read(buf, 0, buf.size)
            }
        } finally {
            tamperedDs.close()
        }
        assertTrue(
            "verifyAndHashV2File must also fail on tampered chunk",
            ChunkedVideoCrypto.verifyAndHashV2File(tamperedFile, tamperedId, encryptionService).isFailure
        )

        // 2) Swap encrypted chunk 0 and chunk 1 bytes on disk -> AAD chunkIndex binding must reject
        val swappedId = "swapped-chunk-item"
        val swappedFile = writeFreshV2Item(swappedId)
        val chunkLen = header.expectedEncryptedChunkLength(0)
        assertEquals(chunkLen, header.expectedEncryptedChunkLength(1))
        RandomAccessFile(swappedFile, "rw").use { raf ->
            val chunk0 = ByteArray(chunkLen)
            val chunk1 = ByteArray(chunkLen)
            raf.seek(header.chunkFileOffset(0))
            raf.readFully(chunk0)
            raf.seek(header.chunkFileOffset(1))
            raf.readFully(chunk1)

            raf.seek(header.chunkFileOffset(0))
            raf.write(chunk1)
            raf.seek(header.chunkFileOffset(1))
            raf.write(chunk0)
        }

        val swappedDs = SecureVaultDataSource(swappedId, storageService, encryptionService)
        swappedDs.open(DataSpec.Builder().setUri(Uri.parse("vault://video/$swappedId")).build())
        try {
            val buf = ByteArray(1024)
            assertThrows(IOException::class.java) {
                swappedDs.read(buf, 0, buf.size)
            }
        } finally {
            swappedDs.close()
        }

        // 3) Mismatched fileId (rename/copy v2 file under another itemId) -> AAD fileId binding must reject
        val otherItemId = "mismatched-file-id"
        val otherFile = File(tamperedFile.parentFile, "$otherItemId.enc")
        val cleanSourceFile = writeFreshV2Item("clean-source-for-rename")
        cleanSourceFile.copyTo(otherFile, overwrite = true)

        val wrongIdDs = SecureVaultDataSource(otherItemId, storageService, encryptionService)
        wrongIdDs.open(DataSpec.Builder().setUri(Uri.parse("vault://video/$otherItemId")).build())
        try {
            val buf = ByteArray(1024)
            assertThrows(IOException::class.java) {
                wrongIdDs.read(buf, 0, buf.size)
            }
        } finally {
            wrongIdDs.close()
        }
    }

    @Test
    fun `legacy v1 encrypted video still decrypts, seeks, exports, and zeroes buffer on close`(): Unit = runBlocking {
        val v1Id = "legacy-v1-video"
        val v1Plaintext = buildSyntheticMp4Bytes(128 * 1024)
        val sha256 = sha256Hex(v1Plaintext)

        metadataService.saveMetadata(
            BaseVaultItem(
                id = v1Id,
                title = "Legacy V1 Video",
                displayName = "legacy_v1.mp4",
                category = VaultCategoryType.VIDEOS,
                checksum = sha256,
                checksumAlgorithm = "SHA-256",
                sizeBytes = v1Plaintext.size.toLong()
            )
        ).getOrThrow()

        val encryptedV1 = encryptionService.encrypt(v1Plaintext).getOrThrow()
        storageService.writeEncryptedPayload(v1Id, encryptedV1).getOrThrow()
        storageService.updateLifecycleState(v1Id, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        val encFile = storageService.resolvePayloadFileForRead(v1Id).getOrThrow()
        assertFalse("Legacy v1 file must not have v2 magic header", ChunkedVideoCrypto.isV2File(encFile))

        encryptionService.resetTracking()
        val ds = SecureVaultDataSource(v1Id, storageService, encryptionService)
        val fullRead = readAllFromDataSource(
            ds,
            DataSpec.Builder().setUri(Uri.parse("vault://video/$v1Id")).build()
        )
        assertArrayEquals(v1Plaintext, fullRead)
        assertTrue(
            "Legacy v1 plaintext buffer must be zeroed on close()",
            encryptionService.legacyDecryptedBuffers.isNotEmpty() &&
                encryptionService.legacyDecryptedBuffers.all { buf -> buf.all { it == 0.toByte() } }
        )

        // Seeking in v1 also works
        val seekSlice = readAllFromDataSource(
            ds,
            DataSpec.Builder()
                .setUri(Uri.parse("vault://video/$v1Id"))
                .setPosition(32_768L)
                .setLength(16_384L)
                .build()
        )
        assertArrayEquals(v1Plaintext.copyOfRange(32_768, 32_768 + 16_384), seekSlice)

        // Integrity and export still pass on v1
        assertEquals(IntegrityVerificationState.VERIFIED, integrityService.checkIntegrity(v1Id).state)
        val exported = exportService.exportItem(
            v1Id,
            ExportDestination(mode = ExportDestinationMode.TEMPORARY_CACHE)
        ).getOrThrow()
        assertArrayEquals(v1Plaintext, File(exported).readBytes())
    }

    @Test
    fun `peak buffer use stays at most 2 chunks and evicted or closed or locked buffers are zeroed`(): Unit = runBlocking {
        val totalSize = 3 * 1024 * 1024 + 512 * 1024 // 4 chunks
        val originalBytes = buildSyntheticMp4Bytes(totalSize)
        val itemId = "bounded-memory-video"

        storageService.writeEncryptedPayloadStreaming(itemId) { tempFile ->
            ChunkedVideoCrypto.encryptStreamToFile(
                inputStream = originalBytes.inputStream(),
                outputFile = tempFile,
                fileId = itemId,
                encryptionService = encryptionService
            )
        }.getOrThrow()
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).getOrThrow()

        // 1) Sequential read across all 4 chunks: never more than 2 live chunks; evicted chunks zeroed; close zeroes all
        encryptionService.resetTracking()
        val factory = SecureVaultDataSourceFactory(itemId, storageService, encryptionService, sessionManager)
        val ds = factory.createDataSource() as SecureVaultDataSource
        val readBuf = ByteArray(256 * 1024)
        ds.open(DataSpec.Builder().setUri(Uri.parse("vault://video/$itemId")).build())
        while (true) {
            val n = ds.read(readBuf, 0, readBuf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            assertTrue("Cached chunks must never exceed 2", ds.cachedChunkCountForTesting() <= 2)
        }

        assertEquals(4, encryptionService.decryptedAadBuffers.size)
        assertTrue("Peak cached chunks in DataSource must be <= 2", ds.peakCachedChunksForTesting() <= 2)
        assertTrue(
            "Peak simultaneously live non-zero chunk buffers must be <= 2, was ${encryptionService.maxLiveNonZeroAadBuffersObserved}",
            encryptionService.maxLiveNonZeroAadBuffersObserved <= 2
        )

        // Chunks 0 and 1 must already have been evicted & zeroed while reading chunks 2 and 3
        assertTrue(
            "Evicted chunk 0 buffer must be zeroed",
            encryptionService.decryptedAadBuffers[0].all { it == 0.toByte() }
        )
        assertTrue(
            "Evicted chunk 1 buffer must be zeroed",
            encryptionService.decryptedAadBuffers[1].all { it == 0.toByte() }
        )
        assertEquals(setOf(2, 3), ds.cachedChunkIndicesForTesting())

        ds.close()
        assertEquals(0, ds.cachedChunkCountForTesting())
        assertTrue(
            "All decrypted chunk buffers must be zeroed after DataSource.close()",
            encryptionService.decryptedAadBuffers.all { buf -> buf.all { it == 0.toByte() } }
        )

        // 2) Vault lock mid-stream + releaseAndWipeAll immediately zeroes remaining buffers and blocks further reads
        encryptionService.resetTracking()
        val lockFactory = SecureVaultDataSourceFactory(itemId, storageService, encryptionService, sessionManager)
        val lockDs = lockFactory.createDataSource() as SecureVaultDataSource
        lockDs.open(DataSpec.Builder().setUri(Uri.parse("vault://video/$itemId")).build())
        val smallBuf = ByteArray(4096)
        assertTrue(lockDs.read(smallBuf, 0, smallBuf.size) > 0)
        assertEquals(1, lockDs.cachedChunkCountForTesting())
        assertTrue(
            "Chunk 0 should currently be live in memory before lock",
            encryptionService.decryptedAadBuffers.first().any { it != 0.toByte() }
        )

        // Vault locks + player release cleanup invoked
        sessionManager.lockVaultSessionNow()
        lockFactory.releaseAndWipeAll()

        assertEquals(0, lockDs.cachedChunkCountForTesting())
        assertTrue(
            "Cached chunk buffer must be immediately zeroed on player release / vault lock",
            encryptionService.decryptedAadBuffers.all { buf -> buf.all { it == 0.toByte() } }
        )
        assertThrows(IOException::class.java) {
            lockDs.read(smallBuf, 0, smallBuf.size)
        }
        // Re-unlock vault for clean state, then check factory remains permanently closed once released
        sessionManager.startVaultSession()
        val postReleaseDs = lockFactory.createDataSource() as SecureVaultDataSource
        assertThrows(IOException::class.java) {
            postReleaseDs.open(DataSpec.Builder().setUri(Uri.parse("vault://video/$itemId")).build())
        }
    }
}

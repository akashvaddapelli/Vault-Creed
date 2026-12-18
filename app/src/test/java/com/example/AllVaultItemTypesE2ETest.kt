package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelStore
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
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.document.DocumentImportServiceImpl
import com.example.data.vault.document.model.DocumentImportState
import com.example.data.vault.email.EmailImportServiceImpl
import com.example.data.vault.email.model.EmailContentPayload
import com.example.data.vault.email.model.SecurityQuestionAnswer
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.data.vault.image.model.ImageImportState
import com.example.data.vault.note.NoteImportServiceImpl
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.video.ChunkedVideoCrypto
import com.example.data.vault.video.VideoImportResult
import com.example.data.vault.video.VideoImportServiceImpl
import com.example.data.webvault.FirebaseRefreshResult
import com.example.data.webvault.FirebaseSignInResult
import com.example.data.webvault.PutIndexResult
import com.example.data.webvault.RemoteTrashActionResult
import com.example.data.webvault.UploadUrlResponse
import com.example.data.webvault.WebVaultApi
import com.example.data.webvault.WebVaultAuthClient
import com.example.data.webvault.WebVaultFormat
import com.example.data.webvault.WebVaultIndex
import com.example.data.webvault.WebVaultIndexFetchResult
import com.example.data.webvault.WebVaultKeyProvider
import com.example.data.webvault.WebVaultStatusResponse
import com.example.data.webvault.WebVaultSyncCoordinator
import com.example.data.webvault.WebVaultSyncStore
import com.example.ui.vault.password.PasswordVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class TestVaultAssetContentProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.example.test.vault.assets"
        private val files = mutableMapOf<String, Triple<File, String, String>>()

        fun register(key: String, file: File, displayName: String, mimeType: String): Uri {
            files[key] = Triple(file, displayName, mimeType)
            return Uri.parse("content://$AUTHORITY/assets/$key")
        }

        fun clear() {
            files.clear()
        }
    }

    override fun onCreate(): Boolean = true

    private fun lookup(uri: Uri): Triple<File, String, String>? {
        val key = uri.lastPathSegment ?: return null
        return files[key]
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val (file, displayName, _) = lookup(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val row = cols.map { col ->
            when (col) {
                OpenableColumns.DISPLAY_NAME -> displayName
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }.toTypedArray()
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String? = lookup(uri)?.third

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val (file, _, _) = lookup(uri) ?: return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

private class E2EWebVaultKeyProvider : WebVaultKeyProvider {
    private var key: SecretKey? = null
    override fun getOrCreateKey(): SecretKey {
        if (key == null) {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256)
            key = kg.generateKey()
        }
        return key!!
    }

    override fun getExistingKey(): SecretKey? = key
    override fun deleteKey() {
        key = null
    }
}

private class E2EWebVaultAuthClient : WebVaultAuthClient {
    override suspend fun signInWithPassword(
        apiKey: String,
        email: String,
        passwordChars: CharArray
    ): Result<FirebaseSignInResult> {
        passwordChars.fill('\u0000')
        return Result.success(
            FirebaseSignInResult(
                idToken = "e2e-id-token",
                refreshToken = "e2e-refresh-token",
                expiresInSeconds = 3600L
            )
        )
    }

    override suspend fun refreshIdToken(apiKey: String, refreshToken: String): Result<FirebaseRefreshResult> {
        return Result.success(
            FirebaseRefreshResult(
                idToken = "e2e-refreshed-id-token",
                refreshToken = "e2e-refreshed-refresh-token",
                expiresInSeconds = 3600L
            )
        )
    }
}

private class E2EWebVaultApi(
    passphrase: String = "e2e-passphrase"
) : WebVaultApi {
    private val createdMeta = WebVaultFormat.createMeta(
        passphrase = passphrase,
        recoveryCode = "ABCD-EFGH-JKLM",
        passphraseIterations = 1000,
        recoveryIterations = 1000
    )
    val metaJson: String = WebVaultFormat.encodeMeta(createdMeta.first)
    val masterKey: ByteArray = createdMeta.second

    var remoteIndexBytes: ByteArray? = WebVaultFormat.encodeIndex(WebVaultIndex(), masterKey)
    var indexVersion: String? = "v1"
    val uploadedFiles = LinkedHashMap<String, ByteArray>()
    private var seq = 0

    override suspend fun getStatus(idToken: String): Result<WebVaultStatusResponse> =
        Result.success(WebVaultStatusResponse(trash = true, google = true))

    override suspend fun getMeta(idToken: String): Result<String> = Result.success(metaJson)

    override suspend fun getIndex(idToken: String): Result<WebVaultIndexFetchResult> {
        val bytes = remoteIndexBytes ?: return Result.success(WebVaultIndexFetchResult.NotFound)
        return Result.success(WebVaultIndexFetchResult.Success(bytes, indexVersion))
    }

    override suspend fun putIndex(
        idToken: String,
        encryptedBytes: ByteArray,
        expectedVersion: String?
    ): Result<PutIndexResult> {
        if (expectedVersion != null && expectedVersion != indexVersion) {
            return Result.success(PutIndexResult.Conflict409)
        }
        remoteIndexBytes = encryptedBytes
        indexVersion = "v_${++seq}"
        return Result.success(PutIndexResult.Success(indexVersion))
    }

    override suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse> {
        val id = "drive_item_${++seq}_${SecureRandom().nextInt(10000)}"
        return Result.success(UploadUrlResponse(url = "/api/files/$id", id = id))
    }

    override suspend fun uploadEncryptedFile(idToken: String, uploadUrl: String, file: File): Result<String> {
        val id = uploadUrl.substringAfterLast("/")
        uploadedFiles[id] = file.readBytes()
        return Result.success(id)
    }

    override suspend fun deleteFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> =
        Result.success(RemoteTrashActionResult.Success)

    override suspend fun restoreFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> =
        Result.success(RemoteTrashActionResult.Success)

    override suspend fun purgeFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> {
        uploadedFiles.remove(driveFileId)
        return Result.success(RemoteTrashActionResult.Success)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AllVaultItemTypesE2ETest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var encryptionService: EncryptionServiceImpl
    private lateinit var storageService: StorageServiceImpl
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var integrityService: IntegrityServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var auditLogService: AuditLogServiceImpl
    private lateinit var thumbnailService: ThumbnailServiceImpl
    private lateinit var exportService: ExportServiceImpl
    private lateinit var storageRepository: StorageRepositoryImpl

    private lateinit var syncStore: WebVaultSyncStore
    private lateinit var syncAuth: E2EWebVaultAuthClient
    private lateinit var syncApi: E2EWebVaultApi
    private lateinit var syncCoordinator: WebVaultSyncCoordinator

    private var onlineFlag = false
    private val tempFiles = mutableListOf<File>()
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val testDispatcher = UnconfinedTestDispatcher()

    private fun deleteDatabaseFiles() {
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun buildServicesOnCurrentDb() {
        db = VaultDatabase.getInstance(context)
        storageService = StorageServiceImpl(context)
        metadataService = MetadataServiceImpl(db.vaultDao())
        integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        trashService = TrashServiceImpl(
            vaultDao = db.vaultDao(),
            metadataService = metadataService,
            storageService = storageService,
            syncListener = syncCoordinator.asTrashSyncListener()
        )
        auditLogService = AuditLogServiceImpl(db.auditLogDao())
        thumbnailService = ThumbnailServiceImpl(context, encryptionService)
        exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService,
            onItemSaved = { item -> syncCoordinator.enqueueUpload(item.id) }
        )
    }

    private suspend fun closeAndReopenVaultDatabase() {
        viewModelStores.forEach { it.clear() }
        viewModelStores.clear()
        delay(100L)
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()
        buildServicesOnCurrentDb()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.noBackupFilesDir, "webvault_staging").deleteRecursively()
        File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()
        TestVaultAssetContentProvider.clear()

        val providerInfo = ProviderInfo().apply { authority = TestVaultAssetContentProvider.AUTHORITY }
        Robolectric.buildContentProvider(TestVaultAssetContentProvider::class.java).create(providerInfo)
        ShadowStatFs.registerStats(context.filesDir.absolutePath, 10_000_000, 5_000_000, 4_000_000)

        encryptionService = EncryptionServiceImpl()
        syncStore = WebVaultSyncStore(
            context.getSharedPreferences("e2e_sync_prefs_${System.nanoTime()}", Context.MODE_PRIVATE),
            E2EWebVaultKeyProvider()
        )
        syncAuth = E2EWebVaultAuthClient()
        syncApi = E2EWebVaultApi("e2e-passphrase")
        onlineFlag = false

        syncCoordinator = WebVaultSyncCoordinator(
            context = context,
            store = syncStore,
            authClient = syncAuth,
            api = syncApi,
            syncJobDao = VaultDatabase.liveWebVaultSyncJobDao(context),
            metadataService = MetadataServiceImpl(VaultDatabase.liveVaultDao(context)),
            storageService = StorageServiceImpl(context),
            encryptionService = encryptionService,
            apiKeyProvider = { "e2e-api-key" },
            clock = { 1_700_000_000_000L },
            isOnline = { onlineFlag },
            stagingDir = File(context.noBackupFilesDir, "webvault_staging")
        )

        runBlocking {
            syncCoordinator.connect(
                email = "tester@example.com",
                passwordChars = "test-firebase-pwd".toCharArray(),
                passphraseChars = "e2e-passphrase".toCharArray()
            ).getOrThrow()
        }

        buildServicesOnCurrentDb()
    }

    @After
    fun tearDown() {
        runCatching {
            viewModelStores.forEach { it.clear() }
            viewModelStores.clear()
            tempFiles.forEach { it.delete() }
            tempFiles.clear()
            TestVaultAssetContentProvider.clear()
            runBlocking { syncCoordinator.disconnect() }
            syncCoordinator.shutdownForTesting()
            VaultDatabase.closeAndClearInstance()
            deleteDatabaseFiles()
            File(context.filesDir, "vault").deleteRecursively()
            File(context.noBackupFilesDir, "webvault_staging").deleteRecursively()
            File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME).deleteRecursively()
        }
        Dispatchers.resetMain()
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun assertNotPresentOnDiskOrRoom(
        itemId: String,
        entity: VaultItemEntity,
        forbiddenMarkers: List<ByteArray>,
        label: String
    ) {
        val encFile = runBlocking { storageService.resolvePayloadFileForRead(itemId).getOrThrow() }
        val diskBytes = encFile.readBytes()
        VaultDatabase.checkpointIfOpen(context)
        val dbFileBytes = context.getDatabasePath("vault_metadata.db").readBytes()
        val entitySerialized = listOfNotNull(
            entity.title,
            entity.displayName,
            entity.notes,
            entity.description,
            entity.payloadMetadataJson
        ).joinToString("\n").toByteArray(Charsets.UTF_8)

        forbiddenMarkers.forEach { marker ->
            assertFalse(
                "$label plaintext marker must NOT appear in disk .enc payload",
                containsBytes(diskBytes, marker)
            )
            assertFalse(
                "$label plaintext content marker must NOT appear in Room entity columns",
                containsBytes(entitySerialized, marker)
            )
            assertFalse(
                "$label plaintext content marker must NOT appear in Room database file",
                containsBytes(dbFileBytes, marker)
            )
        }
    }

    private suspend fun assertDrivePayloadRoundTrip(
        itemId: String,
        expectedPlainBytes: ByteArray,
        forbiddenMarkers: List<ByteArray>,
        label: String
    ) {
        onlineFlag = true
        val syncResult = syncCoordinator.runPendingSync(forceImmediate = true)
        assertTrue("Sync failed for $label: ${syncResult.exceptionOrNull()}", syncResult.isSuccess)

        val syncedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull("$label must have metadata after sync", syncedMeta)
        val driveFileId = syncedMeta?.driveFileId
        assertNotNull("$label must have driveFileId populated by Drive upload", driveFileId)

        val uploadedCiphertext = syncApi.uploadedFiles[driveFileId]
        assertNotNull("$label AHF1 ciphertext missing on fake server", uploadedCiphertext)
        uploadedCiphertext!!

        assertTrue(
            "$label Drive payload must start with AHF1 header",
            uploadedCiphertext.size >= 16 &&
                uploadedCiphertext[0] == 'A'.code.toByte() &&
                uploadedCiphertext[1] == 'H'.code.toByte() &&
                uploadedCiphertext[2] == 'F'.code.toByte() &&
                uploadedCiphertext[3] == '1'.code.toByte()
        )
        assertFalse(
            "$label Drive payload must not match plaintext",
            uploadedCiphertext.contentEquals(expectedPlainBytes)
        )
        forbiddenMarkers.forEach { marker ->
            assertFalse(
                "$label plaintext marker must NOT appear in AHF1 Drive payload",
                containsBytes(uploadedCiphertext, marker)
            )
        }

        val remoteIndex = WebVaultFormat.decodeIndex(syncApi.remoteIndexBytes!!, syncApi.masterKey)
        val entry = remoteIndex.files.firstOrNull { it.id == driveFileId }
        assertNotNull("$label must exist in website format v1 index.bin", entry)
        entry!!
        assertEquals(expectedPlainBytes.size.toLong(), entry.size)
        val indexEntryBytes = listOf(
            entry.id,
            entry.name,
            entry.type,
            entry.added,
            entry.keyB64,
            entry.unknownFieldsJson
        ).joinToString("\n").toByteArray(Charsets.UTF_8)
        forbiddenMarkers.forEach { marker ->
            assertFalse(
                "$label plaintext marker must NOT appear in Drive index.bin entry",
                containsBytes(indexEntryBytes, marker)
            )
            assertFalse(
                "$label plaintext marker must NOT appear in encrypted remote index.bin bytes",
                containsBytes(syncApi.remoteIndexBytes!!, marker)
            )
        }

        val fileKey = entry.decodeFileKey()
        val decodedOut = ByteArrayOutputStream()
        val decodedLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(uploadedCiphertext),
            output = decodedOut,
            fileKey = fileKey
        )
        fileKey.fill(0)
        assertEquals(expectedPlainBytes.size.toLong(), decodedLen)
        assertArrayEquals(
            "$label decoded Drive AHF1 bytes must match original exactly",
            expectedPlainBytes,
            decodedOut.toByteArray()
        )
    }

    private suspend fun <T> awaitCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> T?): T {
        return withTimeout(timeoutMs) {
            while (true) {
                val res = predicate()
                if (res != null) return@withTimeout res
                delay(20L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    // -------------------------------------------------------------------------
    // 1. PHOTOS / IMAGES
    // -------------------------------------------------------------------------

    private fun buildSyntheticPng(): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF336699.toInt())
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        // Append trailing marker after IEND? Better: PNG magic header + IHDR are guaranteed in real PNG bytes
        return out.toByteArray()
    }

    @Test
    fun `images - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val pngBytes = buildSyntheticPng()
        val srcFile = File.createTempFile("e2e_photo_", ".png", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(pngBytes)
        }
        val uri = TestVaultAssetContentProvider.register("img1", srcFile, "synthetic_photo.png", "image/png")

        val service = ImageImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = db.vaultDao(),
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val states = service.importImageUri(uri, customTitle = "Test Synthetic Photo").toList()
        val completed = states.filterIsInstance<ImageImportState.Completed>().singleOrNull()
        assertNotNull("Image import failed: $states", completed)
        val itemId = completed!!.item.id

        // Drive payload check before or after reload
        val pngMagic = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        val ihdrMarker = "IHDR".toByteArray(Charsets.US_ASCII)

        val savedEntity = db.vaultDao().getItemById(itemId)!!
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, listOf(pngMagic, ihdrMarker), "Images")

        // Reload DB/services
        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("Test Synthetic Photo", reloadedMeta?.title)
        val decrypted = storageRepository.getItemRawBytes(itemId).getOrThrow()
        assertArrayEquals(pngBytes, decrypted)

        // Drive upload payload check (v1 AHF1 + index k)
        assertDrivePayloadRoundTrip(itemId, pngBytes, listOf(pngMagic, ihdrMarker), "Images")
    }

    @Test
    fun `images - delete and restore keeps content intact`() = runBlocking {
        val pngBytes = buildSyntheticPng()
        val srcFile = File.createTempFile("e2e_photo_trash_", ".png", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(pngBytes)
        }
        val uri = TestVaultAssetContentProvider.register("img_trash", srcFile, "trash_photo.png", "image/png")
        val service = ImageImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = db.vaultDao(),
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val itemId = service.importImageUri(uri, customTitle = "Trash Photo")
            .toList().filterIsInstance<ImageImportState.Completed>().single().item.id

        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertArrayEquals(pngBytes, storageRepository.getItemRawBytes(itemId).getOrThrow())
    }

    // -------------------------------------------------------------------------
    // 2. VIDEOS (INCLUDING > 5 MB CHUNKED STREAMING)
    // -------------------------------------------------------------------------

    private fun buildSyntheticMp4Over5Mb(): ByteArray {
        val totalSize = 5 * 1024 * 1024 + 262_144 // 5.25 MiB (6 x 1 MiB chunks)
        val data = ByteArray(totalSize)
        java.util.Random(0x1357_2468L).nextBytes(data)
        val ftypPrefix = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte()
        )
        System.arraycopy(ftypPrefix, 0, data, 0, ftypPrefix.size)
        val secretMarker = "SYNTHETIC_VIDEO_SECRET_FRAME_MARKER_9911".toByteArray(Charsets.UTF_8)
        System.arraycopy(secretMarker, 0, data, 4096, secretMarker.size)
        return data
    }

    @Test
    fun `videos - over 5MB streaming save, reload, encrypted at rest, and AHF1 drive upload payload`() = runBlocking {
        val videoBytes = buildSyntheticMp4Over5Mb()
        val srcFile = File.createTempFile("e2e_video_5mb_", ".mp4", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(videoBytes)
        }
        val uri = TestVaultAssetContentProvider.register("vid1", srcFile, "big_clip.mp4", "video/mp4")

        val videoService = VideoImportServiceImpl(
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            thumbnailService = thumbnailService,
            auditLogService = auditLogService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val res = videoService.importVideoFromUri(context, uri, customTitle = "Large Test Video")
        assertTrue("Expected VideoImportResult.Success, got $res", res is VideoImportResult.Success)
        val itemId = (res as VideoImportResult.Success).itemPayload.metadata.id

        // Confirm v2 multi-chunk streaming container on disk (>5 chunks at 1 MiB chunk size)
        val diskFile = storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        assertTrue(ChunkedVideoCrypto.isV2File(diskFile))
        val v2Header = ChunkedVideoCrypto.readHeaderFromFile(diskFile)
        assertEquals(6, v2Header.chunkCount)
        assertEquals(videoBytes.size.toLong(), v2Header.originalLength)

        val ftypMarker = "ftypisom".toByteArray(Charsets.US_ASCII)
        val secretMarker = "SYNTHETIC_VIDEO_SECRET_FRAME_MARKER_9911".toByteArray(Charsets.UTF_8)
        val savedEntity = db.vaultDao().getItemById(itemId)!!
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, listOf(ftypMarker, secretMarker), "Videos")

        // Reload DB/services and stream-decrypt v2 file back to exact >5 MB original
        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("Large Test Video", reloadedMeta?.title)

        val reloadedDiskFile = storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        val streamedOut = ByteArrayOutputStream(videoBytes.size)
        ChunkedVideoCrypto.decryptV2FileToStream(reloadedDiskFile, itemId, streamedOut, encryptionService).getOrThrow()
        assertArrayEquals(videoBytes, streamedOut.toByteArray())

        // Drive upload payload check (>5 MB AHF1 multi-chunk streaming round-trip)
        assertDrivePayloadRoundTrip(itemId, videoBytes, listOf(ftypMarker, secretMarker), "Videos >5MB")
    }

    @Test
    fun `videos - over 5MB delete and restore keeps content intact`() = runBlocking {
        val videoBytes = buildSyntheticMp4Over5Mb()
        val srcFile = File.createTempFile("e2e_video_trash_", ".mp4", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(videoBytes)
        }
        val uri = TestVaultAssetContentProvider.register("vid_trash", srcFile, "trash_clip.mp4", "video/mp4")
        val videoService = VideoImportServiceImpl(
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            thumbnailService = thumbnailService,
            auditLogService = auditLogService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val itemId = (videoService.importVideoFromUri(context, uri, customTitle = "Trash Video") as VideoImportResult.Success)
            .itemPayload.metadata.id

        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(itemId).getOrThrow()?.status)

        val restoredFile = storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        val out = ByteArrayOutputStream(videoBytes.size)
        ChunkedVideoCrypto.decryptV2FileToStream(restoredFile, itemId, out, encryptionService).getOrThrow()
        assertArrayEquals(videoBytes, out.toByteArray())
    }

    // -------------------------------------------------------------------------
    // 3. DOCUMENTS
    // -------------------------------------------------------------------------

    private fun buildSyntheticPdf(): ByteArray =
        "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\n% CONFIDENTIAL_PDF_SECRET_ALPHA_9482\n%%EOF\n"
            .toByteArray(Charsets.UTF_8)

    @Test
    fun `documents - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val pdfBytes = buildSyntheticPdf()
        val srcFile = File.createTempFile("e2e_doc_", ".pdf", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(pdfBytes)
        }
        val uri = TestVaultAssetContentProvider.register("doc1", srcFile, "synthetic_report.pdf", "application/pdf")

        val docService = DocumentImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = db.vaultDao(),
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val states = docService.importDocumentUri(uri, customTitle = "Synthetic Report PDF").toList()
        val completed = states.filterIsInstance<DocumentImportState.Completed>().singleOrNull()
        assertNotNull("Document import failed: $states", completed)
        val itemId = completed!!.item.id

        val pdfMagic = "%PDF-1.4".toByteArray(Charsets.US_ASCII)
        val secretText = "CONFIDENTIAL_PDF_SECRET_ALPHA_9482".toByteArray(Charsets.UTF_8)
        val savedEntity = db.vaultDao().getItemById(itemId)!!
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, listOf(pdfMagic, secretText), "Documents")

        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("Synthetic Report PDF", reloadedMeta?.title)
        assertArrayEquals(pdfBytes, storageRepository.getItemRawBytes(itemId).getOrThrow())

        assertDrivePayloadRoundTrip(itemId, pdfBytes, listOf(pdfMagic, secretText), "Documents")
    }

    @Test
    fun `documents - delete and restore keeps content intact`() = runBlocking {
        val pdfBytes = buildSyntheticPdf()
        val srcFile = File.createTempFile("e2e_doc_trash_", ".pdf", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(pdfBytes)
        }
        val uri = TestVaultAssetContentProvider.register("doc_trash", srcFile, "trash_report.pdf", "application/pdf")
        val docService = DocumentImportServiceImpl(
            context = context,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            integrityService = integrityService,
            vaultDao = db.vaultDao(),
            auditLogService = auditLogService,
            thumbnailService = thumbnailService,
            webVaultSyncCoordinator = syncCoordinator
        )
        val itemId = docService.importDocumentUri(uri, customTitle = "Trash PDF")
            .toList().filterIsInstance<DocumentImportState.Completed>().single().item.id

        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertArrayEquals(pdfBytes, storageRepository.getItemRawBytes(itemId).getOrThrow())
    }

    // -------------------------------------------------------------------------
    // 4. EMAILS
    // -------------------------------------------------------------------------

    @Test
    fun `emails - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val emailService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )
        val emailContent = EmailContentPayload(
            emailAddress = "synthetic.mailbox@example.org",
            displayName = "Synthetic Mail Account",
            provider = "ProtonMail",
            recoveryEmail = "backup.synthetic@example.org",
            recoveryPhone = "+15550199999",
            backupCodes = listOf("BACKUP-CODE-778899", "BACKUP-CODE-112233"),
            securityQuestions = listOf(
                SecurityQuestionAnswer("Favorite fictional planet?", "ARR_SECRET_PLANET_42")
            ),
            website = "https://mail.example.org",
            notes = "EMAIL_SECRET_NOTES_XYZ_8899"
        )
        val expectedRawBytes = emailContent.toJsonString().toByteArray(Charsets.UTF_8)

        val created = emailService.createEmailAccount(
            displayName = "Synthetic Mail Account",
            contentPayload = emailContent,
            isFavorite = true,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()
        val itemId = created.id

        val forbidden = listOf(
            "synthetic.mailbox@example.org".toByteArray(),
            "backup.synthetic@example.org".toByteArray(),
            "BACKUP-CODE-778899".toByteArray(),
            "ARR_SECRET_PLANET_42".toByteArray(),
            "EMAIL_SECRET_NOTES_XYZ_8899".toByteArray(),
            "+15550199999".toByteArray()
        )
        val savedEntity = db.vaultDao().getItemById(itemId)!!
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, forbidden, "Emails")

        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("Synthetic Mail Account", reloadedMeta?.title)
        val reloadedEmailPayload = metadataService.getPayload(itemId).getOrThrow() as? VaultItemPayload.Email
        assertEquals("synthetic.mailbox@example.org", reloadedEmailPayload?.emailAddress)
        assertEquals("backup.synthetic@example.org", reloadedEmailPayload?.recoveryEmail)
        val decryptedBytes = storageRepository.getItemRawBytes(itemId).getOrThrow()
        assertArrayEquals(expectedRawBytes, decryptedBytes)
        val decodedPayload = EmailContentPayload.fromJsonString(String(decryptedBytes, Charsets.UTF_8))
        assertEquals(emailContent, decodedPayload)

        assertDrivePayloadRoundTrip(itemId, expectedRawBytes, forbidden, "Emails")
    }

    @Test
    fun `emails - delete and restore keeps content intact`() = runBlocking {
        val emailService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )
        val emailContent = EmailContentPayload(
            emailAddress = "trash.mail@example.org",
            displayName = "Trash Mail Account",
            provider = "Gmail",
            recoveryEmail = "rec@example.org",
            backupCodes = listOf("TRASH-BACKUP-9090"),
            notes = "Keep intact after restore"
        )
        val created = emailService.createEmailAccount(
            displayName = "Trash Mail Account",
            contentPayload = emailContent,
            isFavorite = false,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()
        val itemId = created.id

        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(itemId).getOrThrow()?.status)
        val restored = EmailContentPayload.fromJsonString(
            String(storageRepository.getItemRawBytes(itemId).getOrThrow(), Charsets.UTF_8)
        )
        assertEquals(emailContent, restored)
    }

    // -------------------------------------------------------------------------
    // 5. EMAIL ATTACHMENTS
    // -------------------------------------------------------------------------

    @Test
    fun `email attachments - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val emailService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )
        val parentEmail = emailService.createEmailAccount(
            displayName = "Attachment Parent Account",
            contentPayload = EmailContentPayload(
                emailAddress = "parent@example.org",
                displayName = "Attachment Parent Account",
                provider = "ProtonMail",
                recoveryEmail = "parent.rec@example.org"
            ),
            isFavorite = false,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()

        val attachPlainBytes = "ATTACHMENT_SECRET_PAYLOAD_554433_CONFIDENTIAL".toByteArray(Charsets.UTF_8)
        val srcFile = File.createTempFile("e2e_attach_", ".txt", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(attachPlainBytes)
        }
        val uri = TestVaultAssetContentProvider.register("att1", srcFile, "secret_statement.txt", "text/plain")
        emailService.addAttachment(parentEmail.id, uri, "secret_statement.txt").getOrThrow()

        val attachEntity = db.vaultDao().getAllItemsSync()
            .first { it.category == VaultCategoryType.EMAIL_ATTACHMENT.name }
        val attachId = attachEntity.id

        val forbidden = listOf("ATTACHMENT_SECRET_PAYLOAD_554433_CONFIDENTIAL".toByteArray())
        assertNotPresentOnDiskOrRoom(attachId, attachEntity, forbidden, "Email Attachments")

        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(attachId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("secret_statement.txt", reloadedMeta?.title)
        assertEquals(parentEmail.id, reloadedMeta?.parentEmailId)
        assertArrayEquals(attachPlainBytes, storageRepository.getItemRawBytes(attachId).getOrThrow())

        assertDrivePayloadRoundTrip(attachId, attachPlainBytes, forbidden, "Email Attachments")
    }

    @Test
    fun `email attachments - delete and restore keeps content intact`() = runBlocking {
        val emailService = EmailImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            auditLogService = auditLogService
        )
        val parentEmail = emailService.createEmailAccount(
            displayName = "Attachment Trash Parent",
            contentPayload = EmailContentPayload(
                emailAddress = "parent2@example.org",
                displayName = "Attachment Trash Parent",
                provider = "Gmail",
                recoveryEmail = "rec2@example.org"
            ),
            isFavorite = false,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()

        val attachPlainBytes = "ATTACHMENT_TRASH_RESTORE_BODY_777".toByteArray(Charsets.UTF_8)
        val srcFile = File.createTempFile("e2e_attach_trash_", ".txt", context.cacheDir).apply {
            tempFiles.add(this)
            writeBytes(attachPlainBytes)
        }
        val uri = TestVaultAssetContentProvider.register("att_trash", srcFile, "trash_attach.txt", "text/plain")
        emailService.addAttachment(parentEmail.id, uri, "trash_attach.txt").getOrThrow()
        val attachId = db.vaultDao().getAllItemsSync()
            .first { it.category == VaultCategoryType.EMAIL_ATTACHMENT.name }.id

        assertTrue(trashService.moveToTrash(attachId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(attachId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(attachId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(attachId).getOrThrow()?.status)
        assertArrayEquals(attachPlainBytes, storageRepository.getItemRawBytes(attachId).getOrThrow())
    }

    // -------------------------------------------------------------------------
    // 6. PASSWORDS
    // -------------------------------------------------------------------------

    private fun createPasswordViewModel(): PasswordVaultViewModel {
        val prefs = SecurityPreferences(context)
        val vm = PasswordVaultViewModel(
            vaultDao = db.vaultDao(),
            storageRepository = storageRepository,
            encryptionService = encryptionService,
            storageService = storageService,
            metadataService = metadataService,
            trashService = trashService,
            auditLogService = auditLogService,
            exportService = exportService,
            ioDispatcher = testDispatcher,
            securityPreferences = prefs,
            webVaultSyncCoordinator = syncCoordinator
        )
        val store = ViewModelStore()
        store.put("pw_vm_${System.nanoTime()}", vm)
        viewModelStores.add(store)
        return vm
    }

    @Test
    fun `passwords - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val vm = createPasswordViewModel()
        val secretPassword = "Synthetic!Vault#Password_9482"
        val secretBytes = secretPassword.toByteArray(Charsets.UTF_8)

        vm.savePassword(
            existingItemId = null,
            title = "Synthetic Bank Login",
            username = "synthetic_user_01",
            email = "pw.user@example.org",
            passwordText = secretPassword,
            websiteUrl = "https://bank.example.org",
            recoveryEmail = "pw.recovery@example.org",
            notes = "Synthetic credential record",
            tags = listOf("finance"),
            strengthLabel = "Very Strong"
        )

        val savedEntity = awaitCondition {
            db.vaultDao().getAllItemsSync().firstOrNull {
                it.category == VaultCategoryType.PASSWORDS.name && it.title == "Synthetic Bank Login"
            }
        }
        val itemId = savedEntity.id

        val forbidden = listOf(
            secretBytes,
            "synthetic_user_01".toByteArray(),
            "pw.user@example.org".toByteArray(),
            "https://bank.example.org".toByteArray(),
            "pw.recovery@example.org".toByteArray(),
            "Synthetic credential record".toByteArray()
        )
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, forbidden, "Passwords")
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(itemId))

        // Reload DB/services
        closeAndReopenVaultDatabase()
        val reloadedPayload = metadataService.getPayload(itemId).getOrThrow() as? VaultItemPayload.Password
        assertNotNull(reloadedPayload)
        assertEquals("Synthetic Bank Login", reloadedPayload?.metadata?.title)
        assertEquals("synthetic_user_01", reloadedPayload?.username)
        assertEquals("pw.user@example.org", reloadedPayload?.email)
        assertEquals("https://bank.example.org", reloadedPayload?.websiteUrl)
        assertEquals("pw.recovery@example.org", reloadedPayload?.recoveryEmail)
        assertEquals("Synthetic credential record", reloadedPayload?.metadata?.notes)
        val decryptedPwd = String(storageRepository.getItemRawBytes(itemId).getOrThrow(), Charsets.UTF_8)
        assertEquals(secretPassword, decryptedPwd)

        assertDrivePayloadRoundTrip(itemId, secretBytes, forbidden, "Passwords")
    }

    @Test
    fun `passwords - delete and restore keeps content intact`() = runBlocking {
        val vm = createPasswordViewModel()
        val secretPassword = "Trashable!Password#5511"

        vm.savePassword(
            existingItemId = null,
            title = "Trashable Password Entry",
            username = "trash_user",
            email = "trash.pw@example.org",
            passwordText = secretPassword,
            websiteUrl = "https://trash.example.org",
            recoveryEmail = "",
            notes = "Delete restore test",
            tags = emptyList(),
            strengthLabel = "Strong"
        )

        val savedEntity = awaitCondition {
            db.vaultDao().getAllItemsSync().firstOrNull {
                it.category == VaultCategoryType.PASSWORDS.name && it.title == "Trashable Password Entry"
            }
        }
        val itemId = savedEntity.id
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(itemId))
        val payloadItem = metadataService.getPayload(itemId).getOrThrow() as VaultItemPayload.Password

        // Real PasswordVaultViewModel delete path (calls trashService.moveToTrash(itemId))
        vm.clearNotice()
        vm.moveToTrash(listOf(payloadItem))
        awaitCondition { vm.userNotice.value?.takeIf { it.contains("Recently deleted") } }

        val afterTrashMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertEquals(
            "Password must transition to TRASHED in Room after moveToTrash",
            VaultItemStatus.TRASHED,
            afterTrashMeta?.status
        )
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(itemId))

        vm.clearNotice()
        vm.restoreFromTrash(listOf(payloadItem.copy(metadata = afterTrashMeta!!)))
        awaitCondition { vm.userNotice.value?.takeIf { it.contains("restored") } }

        val afterRestoreMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertEquals(VaultItemStatus.ACTIVE, afterRestoreMeta?.status)
        assertEquals(VaultFileLifecycleState.RESTORED, storageService.getLifecycleState(itemId))
        assertEquals(secretPassword, String(storageRepository.getItemRawBytes(itemId).getOrThrow(), Charsets.UTF_8))
    }

    // -------------------------------------------------------------------------
    // 7. NOTES (INCLUDING VERSION SNAPSHOT CHECK)
    // -------------------------------------------------------------------------

    @Test
    fun `notes - save, reload, encrypted at rest, and drive upload payload round-trip`() = runBlocking {
        val noteService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryptionService,
            auditLogService = auditLogService
        )
        val noteBody = NoteContentPayload(
            markdownContent = "# Secret Project Plan\nSYNTHETIC_NOTE_BODY_SECRET_6622",
            plainTextContent = "Secret Project Plan SYNTHETIC_NOTE_BODY_SECRET_6622",
            wordCount = 4,
            readingTimeEstimate = "1 min read",
            colorAccent = "#3B82F6"
        )
        val expectedBytes = noteBody.toJsonString().toByteArray(Charsets.UTF_8)

        val created = noteService.createNote(
            title = "Synthetic Secret Note",
            contentPayload = noteBody,
            isFavorite = false,
            isPinned = true,
            tags = emptyList()
        ).getOrThrow()
        val itemId = created.id

        val forbidden = listOf("SYNTHETIC_NOTE_BODY_SECRET_6622".toByteArray())
        val savedEntity = db.vaultDao().getItemById(itemId)!!
        assertNotPresentOnDiskOrRoom(itemId, savedEntity, forbidden, "Notes")

        closeAndReopenVaultDatabase()
        val reloadedMeta = metadataService.getMetadata(itemId).getOrThrow()
        assertNotNull(reloadedMeta)
        assertEquals("Synthetic Secret Note", reloadedMeta?.title)
        val reloadedBytes = storageRepository.getItemRawBytes(itemId).getOrThrow()
        assertArrayEquals(expectedBytes, reloadedBytes)
        assertEquals(
            noteBody,
            NoteContentPayload.fromJsonString(String(reloadedBytes, Charsets.UTF_8))
        )

        assertDrivePayloadRoundTrip(itemId, expectedBytes, forbidden, "Notes")
    }

    @Test
    fun `notes - delete and restore keeps content intact`() = runBlocking {
        val noteService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryptionService,
            auditLogService = auditLogService
        )
        val noteBody = NoteContentPayload(
            markdownContent = "Restore note body text 8844",
            plainTextContent = "Restore note body text 8844",
            wordCount = 5,
            readingTimeEstimate = "1 min read"
        )
        val created = noteService.createNote(
            title = "Trash Note Entry",
            contentPayload = noteBody,
            isFavorite = false,
            isPinned = false,
            tags = emptyList()
        ).getOrThrow()
        val itemId = created.id

        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.TRASHED, metadataService.getMetadata(itemId).getOrThrow()?.status)
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertEquals(VaultItemStatus.ACTIVE, metadataService.getMetadata(itemId).getOrThrow()?.status)
        val restored = NoteContentPayload.fromJsonString(
            String(storageRepository.getItemRawBytes(itemId).getOrThrow(), Charsets.UTF_8)
        )
        assertEquals(noteBody, restored)
    }

    // -------------------------------------------------------------------------
    // 8. NOTE VERSION SNAPSHOTS (LOCAL-ONLY SNAPSHOTS CREATED ON UPDATE)
    // -------------------------------------------------------------------------

    @Test
    fun `note version snapshots - save, reload, and encrypted at rest`() = runBlocking {
        val noteService = NoteImportServiceImpl(
            context = context,
            storageRepository = storageRepository,
            metadataService = metadataService,
            encryptionService = encryptionService,
            auditLogService = auditLogService
        )
        val v1Body = NoteContentPayload(
            markdownContent = "SNAPSHOT_V1_SECRET_TEXT_3301",
            plainTextContent = "SNAPSHOT_V1_SECRET_TEXT_3301",
            wordCount = 2,
            readingTimeEstimate = "1 min read"
        )
        val note = noteService.createNote("Versioned Note", v1Body).getOrThrow()
        val v2Body = NoteContentPayload(
            markdownContent = "Updated v2 body",
            plainTextContent = "Updated v2 body",
            wordCount = 3,
            readingTimeEstimate = "1 min read"
        )
        noteService.updateNote(note.id, "Versioned Note", v2Body, false, false, emptyList(), "v2").getOrThrow()

        val snapshotEntity = db.vaultDao().getAllItemsSync()
            .firstOrNull { it.status == VaultItemStatus.VERSION_SNAPSHOT.name }
        assertNotNull(snapshotEntity)
        snapshotEntity!!

        val forbidden = listOf("SNAPSHOT_V1_SECRET_TEXT_3301".toByteArray())
        assertNotPresentOnDiskOrRoom(snapshotEntity.id, snapshotEntity, forbidden, "Note Snapshot")

        closeAndReopenVaultDatabase()
        val reloadedSnap = metadataService.getMetadata(snapshotEntity.id).getOrThrow()
        assertNotNull(reloadedSnap)
        assertTrue(reloadedSnap!!.isVersionSnapshot)
        val snapPayload = NoteContentPayload.fromJsonString(
            String(storageRepository.getItemRawBytes(snapshotEntity.id).getOrThrow(), Charsets.UTF_8)
        )
        assertEquals(v1Body.markdownContent, snapPayload.markdownContent)
    }
}

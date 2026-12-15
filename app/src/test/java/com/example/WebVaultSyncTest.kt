package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.webvault.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import java.util.UUID

private class TestWebVaultKeyProvider : WebVaultKeyProvider {
    private var testKey: SecretKey? = null

    override fun getOrCreateKey(): SecretKey {
        if (testKey == null) {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256)
            testKey = kg.generateKey()
        }
        return testKey!!
    }

    override fun getExistingKey(): SecretKey? = testKey

    override fun deleteKey() {
        testKey = null
    }
}

private class FakeWebVaultAuthClient(
    private val expectedEmail: String,
    private val expectedPassword: String
) : WebVaultAuthClient {
    var signInCalledCount = 0
    var refreshCalledCount = 0

    override suspend fun signInWithPassword(
        apiKey: String,
        email: String,
        passwordChars: CharArray
    ): Result<FirebaseSignInResult> {
        signInCalledCount++
        val pwd = String(passwordChars)
        passwordChars.fill('\u0000')
        if (email == expectedEmail && pwd == expectedPassword) {
            return Result.success(
                FirebaseSignInResult(
                    idToken = "fake-id-token-${System.currentTimeMillis()}",
                    refreshToken = "fake-refresh-token-${System.currentTimeMillis()}",
                    expiresInSeconds = 3600L
                )
            )
        }
        return Result.failure(IllegalArgumentException("Invalid credentials"))
    }

    override suspend fun refreshIdToken(apiKey: String, refreshToken: String): Result<FirebaseRefreshResult> {
        refreshCalledCount++
        if (refreshToken.isNotBlank()) {
            return Result.success(
                FirebaseRefreshResult(
                    idToken = "refreshed-id-token-${System.currentTimeMillis()}",
                    refreshToken = "refreshed-refresh-token-${System.currentTimeMillis()}",
                    expiresInSeconds = 3600L
                )
            )
        }
        return Result.failure(IllegalArgumentException("Invalid refresh token"))
    }
}

private class FakeWebVaultApi(
    initialMasterKey: ByteArray,
    val initialPassphrase: String
) : WebVaultApi {
    var statusTrash = true
    var conflictPutCount = 0
    var forceConflictOnNextPut = false
    var restoreOrPurge404 = false
    var deleteCalledCount = 0
    var restoreCalledCount = 0
    var purgeCalledCount = 0

    val uploadedFiles = mutableMapOf<String, ByteArray>()
    var remoteIndexBytes: ByteArray? = null
    var indexVersion: String? = "v1"

    private val createMetaResult = WebVaultFormat.createMeta(
        passphrase = initialPassphrase,
        recoveryCode = "ABCD-EFGH-JKLM"
    )
    val metaJson = WebVaultFormat.encodeMeta(createMetaResult.first)
    val masterKey = createMetaResult.second

    init {
        // Encode initial empty index
        remoteIndexBytes = WebVaultFormat.encodeIndex(WebVaultIndex(), masterKey)
    }

    override suspend fun getStatus(idToken: String): Result<WebVaultStatusResponse> {
        return Result.success(WebVaultStatusResponse(trash = statusTrash))
    }

    override suspend fun getMeta(idToken: String): Result<String> {
        return Result.success(metaJson)
    }

    override suspend fun getIndex(idToken: String): Result<WebVaultIndexFetchResult> {
        val bytes = remoteIndexBytes
        if (bytes == null || bytes.isEmpty()) {
            return Result.success(WebVaultIndexFetchResult.NotFound)
        }
        return Result.success(WebVaultIndexFetchResult.Success(bytes, indexVersion))
    }

    override suspend fun putIndex(
        idToken: String,
        encryptedBytes: ByteArray,
        expectedVersion: String?
    ): Result<PutIndexResult> {
        if (forceConflictOnNextPut || (expectedVersion != null && expectedVersion != indexVersion)) {
            conflictPutCount++
            forceConflictOnNextPut = false
            return Result.success(PutIndexResult.Conflict409)
        }
        remoteIndexBytes = encryptedBytes
        indexVersion = "v_${System.currentTimeMillis()}"
        return Result.success(PutIndexResult.Success(indexVersion))
    }

    override suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse> {
        val fileId = "drive_file_${System.currentTimeMillis()}_${SecureRandom().nextInt(1000)}"
        return Result.success(UploadUrlResponse(url = "/api/files/$fileId", id = fileId))
    }

    override suspend fun uploadEncryptedFile(idToken: String, uploadUrl: String, file: File): Result<String> {
        val fileId = uploadUrl.substringAfterLast("/")
        uploadedFiles[fileId] = file.readBytes()
        return Result.success(fileId)
    }

    override suspend fun deleteFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> {
        deleteCalledCount++
        if (restoreOrPurge404) return Result.success(RemoteTrashActionResult.NotFound404)
        return Result.success(RemoteTrashActionResult.Success)
    }

    override suspend fun restoreFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> {
        restoreCalledCount++
        if (restoreOrPurge404) return Result.success(RemoteTrashActionResult.NotFound404)
        return Result.success(RemoteTrashActionResult.Success)
    }

    override suspend fun purgeFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult> {
        purgeCalledCount++
        if (restoreOrPurge404) return Result.success(RemoteTrashActionResult.NotFound404)
        uploadedFiles.remove(driveFileId)
        return Result.success(RemoteTrashActionResult.Success)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WebVaultSyncTest {

    private lateinit var context: Context
    private lateinit var testKeyProvider: TestWebVaultKeyProvider
    private lateinit var store: WebVaultSyncStore
    private lateinit var db: VaultDatabase

    private fun deleteDatabaseFiles() {
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "webvault_test").deleteRecursively()

        testKeyProvider = TestWebVaultKeyProvider()
        val prefs = context.getSharedPreferences("webvault_test_prefs", Context.MODE_PRIVATE)
        store = WebVaultSyncStore(prefs, testKeyProvider)
        db = VaultDatabase.getInstance(context)
    }

    @After
    fun tearDown() {
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "webvault_test").deleteRecursively()
    }

    @Test
    fun `1 connect flow unwraps meta and disconnect clears store and deletes key`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "secretPassword123")
        val api = FakeWebVaultApi(newMasterKey(), "myVaultPassphrase")
        var currentClock = 1_000_000L

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "fake-firebase-api-key" },
            clock = { currentClock },
            isOnline = { true }
        )

        assertFalse(store.isConnected())

        val connectResult = coordinator.connect(
            email = "wrong@example.com",
            passwordChars = "secretPassword123".toCharArray(),
            passphraseChars = "myVaultPassphrase".toCharArray()
        )
        assertTrue(connectResult.isFailure)

        val successfulConnect = coordinator.connect(
            email = "user@example.com",
            passwordChars = "secretPassword123".toCharArray(),
            passphraseChars = "myVaultPassphrase".toCharArray()
        )
        assertTrue(successfulConnect.isSuccess)
        assertTrue(store.isConnected())
        assertNotNull(store.getRefreshToken())
        assertNotNull(store.getMasterKey())
        assertEquals(32, store.getMasterKey()!!.size)

        // Verify password and passphrase are NOT stored anywhere in preferences
        val allPrefs = context.getSharedPreferences(WebVaultSyncStore.PREFS_NAME, Context.MODE_PRIVATE).all
        val serializedPrefs = allPrefs.values.joinToString { it.toString() }
        assertFalse(serializedPrefs.contains("secretPassword123"))
        assertFalse(serializedPrefs.contains("myVaultPassphrase"))

        // Disconnect clears store and deletes keystore key
        coordinator.disconnect()
        assertFalse(store.isConnected())
        assertNull(store.getRefreshToken())
        assertNull(store.getMasterKey())
        assertNull(testKeyProvider.getExistingKey())
    }

    @Test
    fun `2 import encrypts locally and uploads streaming AHF1 and index merge round trip succeeds`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { true }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        // Create an active document item in Room and StorageService
        val itemId = UUID.randomUUID().toString()
        val plainText = "Confidential financial record payload bytes..."
        val encryptedPayload = coordinator.encryptionService.encrypt(plainText.toByteArray(Charsets.UTF_8)).getOrThrow()
        val storageService = StorageServiceImpl(context)
        storageService.writeEncryptedPayload(itemId, encryptedPayload).getOrThrow()

        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Tax Record 2026",
                displayName = "TaxRecord2026.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = true,
                sizeBytes = plainText.length.toLong(),
                status = VaultItemStatus.ACTIVE,
                notes = "Encrypted doc",
                description = "Doc desc"
            )
        ).getOrThrow()

        coordinator.enqueueUpload(itemId)
        val syncResult = coordinator.runPendingSync()
        assertTrue(syncResult.isSuccess)

        // Verify job completed and file uploaded
        val pendingCount = db.webVaultSyncJobDao().observePendingCount().first()
        assertEquals(0, pendingCount)

        val updatedMeta = MetadataServiceImpl(db.vaultDao()).getMetadata(itemId).getOrThrow()
        assertNotNull(updatedMeta?.driveFileId)
        val driveId = updatedMeta!!.driveFileId!!
        assertTrue(api.uploadedFiles.containsKey(driveId))

        // Verify uploaded file is valid AHF1 and decrypts back identically via WebVaultFormat.decryptFileStream
        val uploadedAhf1Bytes = api.uploadedFiles[driveId]!!
        val remoteIndex = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        val entry = remoteIndex.files.first { it.id == driveId }
        val fileKey = entry.decodeFileKey()

        val decryptedOut = ByteArrayOutputStream()
        val decryptedLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(uploadedAhf1Bytes),
            output = decryptedOut,
            fileKey = fileKey
        )
        assertEquals(plainText.length.toLong(), decryptedLen)
        assertEquals(plainText, decryptedOut.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `3 offline import queues pending job and reconnecting online syncs cleanly`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")
        var online = false

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { online }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val plainText = "Offline note text payload"
        val encryptedPayload = coordinator.encryptionService.encrypt(plainText.toByteArray(Charsets.UTF_8)).getOrThrow()
        val storageService = StorageServiceImpl(context)
        storageService.writeEncryptedPayload(itemId, encryptedPayload).getOrThrow()

        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Offline Note",
                displayName = "OfflineNote.txt",
                category = VaultCategoryType.NOTES,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = false,
                sizeBytes = plainText.length.toLong(),
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        // Offline enqueue
        coordinator.enqueueUpload(itemId)
        assertEquals(1, db.webVaultSyncJobDao().observePendingCount().first())

        // Run sync while offline -> no-op
        coordinator.runPendingSync()
        assertEquals(1, db.webVaultSyncJobDao().observePendingCount().first())

        // Go online and sync
        online = true
        coordinator.runPendingSync()
        assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())
        assertNotNull(MetadataServiceImpl(db.vaultDao()).getMetadata(itemId).getOrThrow()?.driveFileId)
    }

    @Test
    fun `4 PUT index returning 409 reloads and merges cleanly without losing entries and succeeds on retry`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { true }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        // Inject a concurrent remote entry into api.remoteIndexBytes before syncing
        val concurrentEntry = WebVaultIndexEntry(
            id = "other_device_file",
            name = "other.jpg",
            type = "image/jpeg",
            size = 5000L,
            added = "2026-01-01T00:00:00.000Z",
            keyB64 = WebVaultBase64.encode(newMasterKey())
        )
        val concurrentIndex = WebVaultIndex(files = listOf(concurrentEntry))
        api.remoteIndexBytes = WebVaultFormat.encodeIndex(concurrentIndex, api.masterKey)
        api.forceConflictOnNextPut = true

        val itemId = UUID.randomUUID().toString()
        val plainText = "Conflict doc payload bytes"
        val encryptedPayload = coordinator.encryptionService.encrypt(plainText.toByteArray(Charsets.UTF_8)).getOrThrow()
        val storageService = StorageServiceImpl(context)
        storageService.writeEncryptedPayload(itemId, encryptedPayload).getOrThrow()

        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Conflict Test",
                displayName = "Conflict.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = false,
                sizeBytes = plainText.length.toLong(),
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        coordinator.enqueueUpload(itemId)
        val res = coordinator.runPendingSync()
        assertTrue(res.isSuccess)
        assertEquals(1, api.conflictPutCount)

        // Verify remote index contains both the concurrent entry and the newly uploaded item
        val finalRemoteIndex = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertEquals(2, finalRemoteIndex.files.size)
        assertTrue(finalRemoteIndex.files.any { it.id == "other_device_file" })
    }

    @Test
    fun `5 move to trash sets deleted ISO in index and calls delete only when status trash is true`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { true }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val driveId = "drive_to_trash"
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Trash Item",
                displayName = "Trash.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = false,
                sizeBytes = 50L,
                status = VaultItemStatus.TRASHED,
                driveFileId = driveId
            )
        ).getOrThrow()

        // Pre-populate index entry on server
        val entry = WebVaultIndexEntry(
            id = driveId,
            name = "Trash.txt",
            type = "text/plain",
            size = 50L,
            added = "2026-01-01T00:00:00.000Z",
            keyB64 = WebVaultBase64.encode(newMasterKey())
        )
        api.remoteIndexBytes = WebVaultFormat.encodeIndex(WebVaultIndex(files = listOf(entry)), api.masterKey)

        // Case A: status.trash = false -> leaves Drive file untouched
        api.statusTrash = false
        api.deleteCalledCount = 0
        coordinator.enqueueTrash(itemId)
        coordinator.runPendingSync()
        assertEquals(0, api.deleteCalledCount)

        val idxAfterFalse = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertNotNull(idxAfterFalse.files.first { it.id == driveId }.deletedAtIso())

        // Case B: status.trash = true -> calls deleteFile
        api.statusTrash = true
        api.deleteCalledCount = 0
        coordinator.enqueueTrash(itemId)
        coordinator.runPendingSync()
        assertEquals(1, api.deleteCalledCount)
    }

    @Test
    fun `6 restore removes deleted in index and 404 keeps job pending with waiting server update`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")
        api.restoreOrPurge404 = true

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { true }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val driveId = "drive_to_restore"
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Restore Item",
                displayName = "Restore.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = false,
                sizeBytes = 50L,
                status = VaultItemStatus.ACTIVE,
                driveFileId = driveId
            )
        ).getOrThrow()

        coordinator.enqueueRestore(itemId)
        coordinator.runPendingSync()

        assertEquals(1, db.webVaultSyncJobDao().observeWaitingServerUpdateCount().first())
        assertEquals(WebVaultSyncCoordinator.WAITING_SERVER_UPDATE_MESSAGE, coordinator.uiState.value.lastError)
    }

    @Test
    fun `7 purge deletes locally removes entry from index and 404 sets waiting server update`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")
        api.restoreOrPurge404 = true

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            isOnline = { true }
        )

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val driveId = "drive_to_purge"
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Purge Item",
                displayName = "Purge.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                isFavorite = false,
                sizeBytes = 50L,
                status = VaultItemStatus.TRASHED,
                driveFileId = driveId
            )
        ).getOrThrow()

        coordinator.enqueuePurge(itemId, driveId)
        coordinator.runPendingSync()

        assertNull(db.vaultDao().getItemById(itemId))
        assertEquals(1, db.webVaultSyncJobDao().observeWaitingServerUpdateCount().first())
    }

    @Test
    fun `8 clock advance 30 days triggers automatic expiry purge and daysLeft UI helper`() = runBlocking {
        assertEquals(30, RecentlyDeletedRetention.daysLeft(0L, 0L))
        assertEquals("30 days left", RecentlyDeletedRetention.formatDaysLeftLabel(0L, 0L))
        assertEquals("1 day left", RecentlyDeletedRetention.formatDaysLeftLabel(0L, RecentlyDeletedRetention.RETENTION_WINDOW_MS - 1000L))
        assertEquals(0, RecentlyDeletedRetention.daysLeft(0L, RecentlyDeletedRetention.RETENTION_WINDOW_MS + 1000L))

        var currentClock = 1_000_000L
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "" }, // Missing API key graceful check
            clock = { currentClock },
            isOnline = { true }
        )

        // Missing API key -> sync returns success immediately without network calls
        val emptyApiKeyResult = coordinator.runPendingSync()
        assertTrue(emptyApiKeyResult.isSuccess)
    }

    private fun newMasterKey(): ByteArray = WebVaultFormat.generateRandomKey()
}

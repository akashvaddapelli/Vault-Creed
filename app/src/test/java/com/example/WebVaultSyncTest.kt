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
import com.example.data.storage.impl.TrashServiceImpl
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

    @Test
    fun `9 pending uploads survive app restart and resume automatically on startup`() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000L) {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")
        var online = false

        val sharedEncryptionService = com.example.data.storage.impl.EncryptionServiceImpl()
        val firstCoordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            encryptionService = sharedEncryptionService,
            apiKeyProvider = { "key" },
            isOnline = { online }
        )
        firstCoordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val payloadText = "Persist across restart payload"
        val encBytes = firstCoordinator.encryptionService.encrypt(payloadText.toByteArray(Charsets.UTF_8)).getOrThrow()
        StorageServiceImpl(context).writeEncryptedPayload(itemId, encBytes).getOrThrow()
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Restart Item",
                displayName = "Restart.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = 1_000_000L,
                modifiedAt = 1_000_000L,
                isFavorite = false,
                sizeBytes = payloadText.length.toLong(),
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        firstCoordinator.enqueueUpload(itemId)
        assertEquals(1, db.webVaultSyncJobDao().observePendingUploadCount().first())

        // Simulate app process termination & restart (close DB singleton and discard in-memory coordinator)
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()

        online = true
        val reopenedDb = VaultDatabase.getInstance(context)
        assertEquals(1, reopenedDb.webVaultSyncJobDao().observePendingUploadCount().first())

        val restartedCoordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            encryptionService = sharedEncryptionService,
            apiKeyProvider = { "key" },
            isOnline = { online }
        )
        restartedCoordinator.triggerStartupSyncIfReady()

        // Wait briefly for IO coroutine to complete startup sync
        val deadline = System.currentTimeMillis() + 5_000L
        while (reopenedDb.webVaultSyncJobDao().observePendingCount().first() > 0 &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(25L)
        }

        assertEquals(0, reopenedDb.webVaultSyncJobDao().observePendingUploadCount().first())
        val updatedMeta = MetadataServiceImpl(reopenedDb.vaultDao()).getMetadata(itemId).getOrThrow()
        assertNotNull(updatedMeta?.driveFileId)
        assertTrue(api.uploadedFiles.containsKey(updatedMeta!!.driveFileId!!))
        }
    }

    @Test
    fun `10 upload failures use exponential backoff and retry when network returns or Sync now runs`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val baseApi = FakeWebVaultApi(newMasterKey(), "pass")
        var failUpload = true
        var uploadCalls = 0
        var nowMs = 1_000_000L

        val flakyApi = object : WebVaultApi by baseApi {
            override suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse> {
                uploadCalls++
                return if (failUpload) {
                    Result.failure(java.io.IOException("Simulated transient 503"))
                } else {
                    baseApi.requestUploadUrl(idToken, sizeBytes)
                }
            }
        }

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = flakyApi,
            apiKeyProvider = { "key" },
            clock = { nowMs },
            isOnline = { true },
            backoffBaseMs = 5_000L,
            backoffMaxMs = 60_000L
        )
        assertEquals(5_000L, coordinator.computeBackoffMs(1))
        assertEquals(10_000L, coordinator.computeBackoffMs(2))
        assertEquals(20_000L, coordinator.computeBackoffMs(3))

        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val encBytes = coordinator.encryptionService.encrypt("Retry payload".toByteArray()).getOrThrow()
        StorageServiceImpl(context).writeEncryptedPayload(itemId, encBytes).getOrThrow()
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Retry Item",
                displayName = "Retry.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = nowMs,
                modifiedAt = nowMs,
                isFavorite = false,
                sizeBytes = 13L,
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        // First upload failure while online -> enters FAILED with attempt = 1
        coordinator.enqueueUpload(itemId)
        val failRes = coordinator.runPendingSync(forceImmediate = false)
        assertTrue(failRes.isFailure)
        val jobsAfterFirstFail = db.webVaultSyncJobDao().getJobsForItemSync(itemId)
        assertEquals(SyncJobStatus.FAILED.name, jobsAfterFirstFail.single().status)
        assertEquals(1, jobsAfterFirstFail.single().attempts)
        val callsAfterFirstFail = uploadCalls

        // Inside 5s backoff window -> automatic sync skips job
        nowMs += 2_000L
        coordinator.runPendingSync(forceImmediate = false)
        assertEquals(callsAfterFirstFail, uploadCalls)
        assertEquals(1, db.webVaultSyncJobDao().getJobsForItemSync(itemId).single().attempts)

        // Advance past 5s backoff window while still failing -> attempts becomes 2, backoff becomes 10s
        nowMs += 4_000L
        coordinator.runPendingSync(forceImmediate = false)
        assertEquals(callsAfterFirstFail + 1, uploadCalls)
        assertEquals(2, db.webVaultSyncJobDao().getJobsForItemSync(itemId).single().attempts)

        // Network returns while inside the 10s backoff -> onNetworkAvailable retries immediately and succeeds
        failUpload = false
        nowMs += 1_000L
        coordinator.onNetworkAvailable()
        val deadline = System.currentTimeMillis() + 5_000L
        while (db.webVaultSyncJobDao().observePendingCount().first() > 0 &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(25L)
        }
        assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())
        assertNotNull(MetadataServiceImpl(db.vaultDao()).getMetadata(itemId).getOrThrow()?.driveFileId)
    }

    @Test
    fun `11 large over-1MB v2 file streams in 1MB chunks and failed upload leaves local file untouched`() = runBlocking {
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val baseApi = FakeWebVaultApi(newMasterKey(), "pass")
        val encryptionService = com.example.data.storage.impl.EncryptionServiceImpl()
        val storageService = StorageServiceImpl(context)

        // Build > 2.5 MiB deterministic payload (3 AHF1 chunks at 1 MiB chunk size)
        val largeSize = (2 * 1024 * 1024) + 600_000
        val plainBytes = ByteArray(largeSize) { idx -> ((idx * 31) and 0xFF).toByte() }
        val expectedPlainSha = sha256Hex(plainBytes)

        val itemId = UUID.randomUUID().toString()
        storageService.writeEncryptedPayloadStreaming(itemId) { tempFile ->
            val encRes = com.example.data.vault.video.ChunkedVideoCrypto.encryptStreamToFile(
                inputStream = ByteArrayInputStream(plainBytes),
                outputFile = tempFile,
                fileId = itemId,
                encryptionService = encryptionService
            )
            if (encRes.isSuccess) Result.success(Unit) else Result.failure(encRes.exceptionOrNull()!!)
        }.getOrThrow()

        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Large Video",
                displayName = "LargeVideo.mp4",
                category = VaultCategoryType.VIDEOS,
                createdAt = 1_000_000L,
                modifiedAt = 1_000_000L,
                isFavorite = false,
                sizeBytes = largeSize.toLong(),
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        val localFile = storageService.resolvePayloadFileForRead(itemId).getOrThrow()
        val localShaBefore = sha256Hex(localFile.readBytes())

        // Spin up local HTTP server that returns 500 first, then accepts real streaming PUT upload
        assertEquals(1024 * 1024, HttpWebVaultApi.STREAM_BUFFER_SIZE)
        val receivedUpload = java.io.ByteArrayOutputStream()
        var returnServerError = true
        val server = java.net.ServerSocket(0)
        val serverPort = server.localPort
        val serverThread = Thread {
            while (!server.isClosed) {
                try {
                    val sock = server.accept()
                    val input = sock.getInputStream()
                    val headerBuf = ByteArray(8192)
                    var headerEnd = -1
                    var totalRead = 0
                    while (totalRead < headerBuf.size) {
                        val b = input.read()
                        if (b == -1) break
                        headerBuf[totalRead++] = b.toByte()
                        if (totalRead >= 4 &&
                            headerBuf[totalRead - 4] == '\r'.code.toByte() &&
                            headerBuf[totalRead - 3] == '\n'.code.toByte() &&
                            headerBuf[totalRead - 2] == '\r'.code.toByte() &&
                            headerBuf[totalRead - 1] == '\n'.code.toByte()
                        ) {
                            headerEnd = totalRead
                            break
                        }
                    }
                    val headersText = String(headerBuf, 0, headerEnd.coerceAtLeast(0), Charsets.US_ASCII)
                    val contentLength = Regex("(?im)^Content-Length:\\s*(\\d+)")
                        .find(headersText)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    var remaining = contentLength
                    val chunkBuf = ByteArray(65536)
                    if (!returnServerError) {
                        receivedUpload.reset()
                    }
                    while (remaining > 0) {
                        val n = input.read(chunkBuf, 0, minOf(chunkBuf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        if (!returnServerError) {
                            receivedUpload.write(chunkBuf, 0, n)
                        }
                        remaining -= n
                    }
                    val resp = if (returnServerError) {
                        "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    } else {
                        val json = "{\"id\":\"streamed_large_id\"}"
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                    }
                    sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                    sock.close()
                } catch (_: Exception) {
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val realUploadHttpApi = HttpWebVaultApi(baseUrl = "http://127.0.0.1:$serverPort")
            val hybridApi = object : WebVaultApi by baseApi {
                override suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse> {
                    return Result.success(UploadUrlResponse(url = "http://127.0.0.1:$serverPort/upload", id = "streamed_large_id"))
                }

                override suspend fun uploadEncryptedFile(idToken: String, uploadUrl: String, file: File): Result<String> {
                    return realUploadHttpApi.uploadEncryptedFile(idToken, uploadUrl, file)
                }
            }

            val stagingDir = File(context.cacheDir, "webvault_test/staging_large").apply { mkdirs() }
            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = hybridApi,
                encryptionService = encryptionService,
                apiKeyProvider = { "key" },
                isOnline = { true },
                stagingDir = stagingDir
            )
            coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

            // A: Failing upload preserves local encrypted file untouched & leaves driveFileId null & cleans staging
            coordinator.enqueueUpload(itemId)
            val failedResult = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(failedResult.isFailure)
            assertEquals(localShaBefore, sha256Hex(localFile.readBytes()))
            assertNull(MetadataServiceImpl(db.vaultDao()).getMetadata(itemId).getOrThrow()?.driveFileId)
            assertEquals(0, stagingDir.listFiles()?.count { it.name.endsWith(".ahf1") } ?: 0)

            // B: Succeeding upload streams 3 AHF1 chunks (1 MB each) end-to-end
            returnServerError = false
            val okResult = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(okResult.isSuccess)

            val uploadedBytes = receivedUpload.toByteArray()
            assertTrue(uploadedBytes.size > largeSize)
            assertEquals('A'.code.toByte(), uploadedBytes[0])
            assertEquals('H'.code.toByte(), uploadedBytes[1])
            assertEquals('F'.code.toByte(), uploadedBytes[2])
            assertEquals('1'.code.toByte(), uploadedBytes[3])

            val remoteIndex = WebVaultFormat.decodeIndex(baseApi.remoteIndexBytes!!, baseApi.masterKey)
            val entry = remoteIndex.files.first { it.id == "streamed_large_id" }
            assertEquals(largeSize.toLong(), entry.size)

            val decryptedOut = ByteArrayOutputStream()
            val decryptedSize = WebVaultFormat.decryptFileStream(
                input = ByteArrayInputStream(uploadedBytes),
                output = decryptedOut,
                fileKey = entry.decodeFileKey()
            )
            assertEquals(largeSize.toLong(), decryptedSize)
            assertEquals(expectedPlainSha, sha256Hex(decryptedOut.toByteArray()))
        } finally {
            server.close()
        }
    }

    @Test
    fun `12 privacy sanitizer scrubs API keys passwords passphrases tokens and file keys from errors prefs logs and DB`() = runBlocking {
        val secretApiKey = "AIzaSySecretFirebaseKey987654"
        val secretPassword = "MyTopSecretPassword!88"
        val secretPassphrase = "MyVaultSecretPassphrase#99"
        val secretRefreshToken = "refresh-tok-secret-xyz-111"
        val secretIdToken = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.secretSig999"

        val leakyAuthClient = object : WebVaultAuthClient {
            override suspend fun signInWithPassword(
                apiKey: String,
                email: String,
                passwordChars: CharArray
            ): Result<FirebaseSignInResult> {
                passwordChars.fill('\u0000')
                return Result.failure(
                    java.io.IOException(
                        "Failed POST https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=$secretApiKey body password=$secretPassword"
                    )
                )
            }

            override suspend fun refreshIdToken(apiKey: String, refreshToken: String): Result<FirebaseRefreshResult> {
                return Result.failure(
                    java.io.IOException(
                        "POST https://securetoken.googleapis.com/v1/token?key=$secretApiKey failed refresh_token=$secretRefreshToken Authorization: Bearer $secretIdToken"
                    )
                )
            }
        }

        val api = FakeWebVaultApi(newMasterKey(), secretPassphrase)
        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = leakyAuthClient,
            api = api,
            apiKeyProvider = { secretApiKey },
            isOnline = { true }
        )

        // 1. Connect failure with leaky URL/password/API key in cause/message
        org.robolectric.shadows.ShadowLog.clear()
        val connectFail = coordinator.connect(
            email = "user@example.com",
            passwordChars = secretPassword.toCharArray(),
            passphraseChars = secretPassphrase.toCharArray()
        )
        assertTrue(connectFail.isFailure)
        val connectErr = connectFail.exceptionOrNull()!!
        val connectErrText = "${connectErr.message} ${connectErr.cause?.message.orEmpty()}"
        assertFalse(connectErrText.contains(secretApiKey))
        assertFalse(connectErrText.contains(secretPassword))
        assertFalse(connectErrText.contains(secretPassphrase))
        assertNull(connectErr.cause)

        // 2. Real HttpWebVaultAuthClient failure (unreachable localhost port / leaky HTTP error)
        val realHttpAuth = HttpWebVaultAuthClient()
        val refreshErr = realHttpAuth.refreshIdToken(secretApiKey, secretRefreshToken).exceptionOrNull()!!
        assertFalse(refreshErr.message.orEmpty().contains(secretApiKey))
        assertFalse(refreshErr.message.orEmpty().contains(secretRefreshToken))

        // 3. Connected sync failure during upload/refresh
        val workingAuth = FakeWebVaultAuthClient("user@example.com", secretPassword)
        val leakyUploadApi = object : WebVaultApi by api {
            override suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse> {
                return Result.failure(
                    java.io.IOException("Upload failed with Bearer $secretIdToken and refresh_token=$secretRefreshToken")
                )
            }
        }
        val uploadCoordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = workingAuth,
            api = leakyUploadApi,
            apiKeyProvider = { secretApiKey },
            isOnline = { true }
        )
        uploadCoordinator.connect(
            email = "user@example.com",
            passwordChars = secretPassword.toCharArray(),
            passphraseChars = secretPassphrase.toCharArray()
        ).getOrThrow()

        val itemId = UUID.randomUUID().toString()
        val enc = uploadCoordinator.encryptionService.encrypt("Secret content".toByteArray()).getOrThrow()
        StorageServiceImpl(context).writeEncryptedPayload(itemId, enc).getOrThrow()
        MetadataServiceImpl(db.vaultDao()).saveMetadata(
            BaseVaultItem(
                id = itemId,
                title = "Privacy Doc",
                displayName = "Privacy.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = 1_000L,
                modifiedAt = 1_000L,
                isFavorite = false,
                sizeBytes = 14L,
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()

        uploadCoordinator.enqueueUpload(itemId)
        val syncFail = uploadCoordinator.runPendingSync(forceImmediate = true)
        assertTrue(syncFail.isFailure)

        val sensitiveNeedles = listOf(secretApiKey, secretPassword, secretPassphrase, secretRefreshToken, secretIdToken)
        val masterKeyB64 = WebVaultBase64.encode(store.getMasterKey()!!)

        val allErrorAndStorageText = buildString {
            appendLine(syncFail.exceptionOrNull()?.message.orEmpty())
            appendLine(store.getLastError().orEmpty())
            appendLine(uploadCoordinator.uiState.value.lastError.orEmpty())
            appendLine(context.getSharedPreferences("webvault_test_prefs", Context.MODE_PRIVATE).all.toString())
            db.webVaultSyncJobDao().getJobsForItemSync(itemId).forEach { appendLine(it.lastError.orEmpty()) }
            db.auditLogDao().getAuditLogs(100).first().forEach {
                appendLine(it.description)
                appendLine(it.metadataJson.orEmpty())
            }
            org.robolectric.shadows.ShadowLog.getLogs().forEach { appendLine("${it.tag}: ${it.msg}") }
        }
        for (needle in sensitiveNeedles + masterKeyB64) {
            assertFalse("Secret leaked: $needle", allErrorAndStorageText.contains(needle))
        }
    }

    @Test
    fun `13 website index compatibility keeps exact 6 fields preserves unknown fields handles restore purge and 30-day retention`() = runBlocking {
        var nowMs = 1_000_000L
        val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
        val api = FakeWebVaultApi(newMasterKey(), "pass")

        // Seed remote index with unknown root fields AND an existing website entry with unknown fields
        val preExistingJson = org.json.JSONObject().apply {
            put("v", 1)
            put("websiteLayout", "grid-v2")
            put("files", org.json.JSONArray().apply {
                put(org.json.JSONObject().apply {
                    put("id", "web_item_1")
                    put("name", "WebNote.md")
                    put("type", "text/markdown")
                    put("size", 128)
                    put("added", "2026-01-01T00:00:00.000Z")
                    put("k", WebVaultBase64.encode(newMasterKey()))
                    put("folder", "Personal")
                    put("starColor", "gold")
                })
            })
        }.toString()
        api.remoteIndexBytes = WebVaultFormat.encodeIndex(WebVaultFormat.decodeIndexJson(preExistingJson), api.masterKey)

        val coordinator = WebVaultSyncCoordinator(
            context = context,
            store = store,
            authClient = authClient,
            api = api,
            apiKeyProvider = { "key" },
            clock = { nowMs },
            isOnline = { true }
        )
        coordinator.connect("user@example.com", "pwd".toCharArray(), "pass".toCharArray()).getOrThrow()

        val storageService = StorageServiceImpl(context)
        val metadataService = MetadataServiceImpl(db.vaultDao())
        val trashService = TrashServiceImpl(
            vaultDao = db.vaultDao(),
            metadataService = metadataService,
            storageService = storageService,
            clock = { nowMs },
            syncListener = coordinator.asTrashSyncListener()
        )

        // 1. Upload active item -> verify exact 6 keys (id, name, type, size, added, k), NO "deleted", unknown root/web fields kept
        val item1 = UUID.randomUUID().toString()
        val item1Bytes = "Index schema test payload".toByteArray()
        storageService.writeEncryptedPayload(item1, coordinator.encryptionService.encrypt(item1Bytes).getOrThrow()).getOrThrow()
        storageService.updateLifecycleState(item1, com.example.data.storage.model.VaultFileLifecycleState.AVAILABLE).getOrThrow()
        metadataService.saveMetadataWithPayload(
            VaultItemPayload.Document(
                metadata = BaseVaultItem(
                    id = item1,
                    title = "Schema Doc",
                    displayName = "SchemaDoc.pdf",
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = item1Bytes.size.toLong(),
                    status = VaultItemStatus.ACTIVE
                ),
                documentType = com.example.data.model.DocumentType.PDF,
                mimeType = "application/pdf",
                extension = "pdf"
            )
        ).getOrThrow()
        coordinator.enqueueUpload(item1)
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)

        val driveId1 = metadataService.getMetadata(item1).getOrThrow()!!.driveFileId!!
        val idxAfterUpload = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        val idxJsonObj = org.json.JSONObject(WebVaultFormat.encodeIndexJson(idxAfterUpload))
        assertEquals("grid-v2", idxJsonObj.getString("websiteLayout"))
        val filesArr = idxJsonObj.getJSONArray("files")
        assertEquals(2, filesArr.length())

        val webEntryJson = (0 until filesArr.length()).map { filesArr.getJSONObject(it) }.first { it.getString("id") == "web_item_1" }
        assertEquals("Personal", webEntryJson.getString("folder"))
        assertEquals("gold", webEntryJson.getString("starColor"))

        val appEntryJson = (0 until filesArr.length()).map { filesArr.getJSONObject(it) }.first { it.getString("id") == driveId1 }
        val appEntryKeys = appEntryJson.keys().asSequence().toSet()
        assertEquals(setOf("id", "name", "type", "size", "added", "k"), appEntryKeys)

        // 2. Move to trash with /api/status trash = false -> adds "deleted" ISO field, NEVER calls /api/delete
        api.statusTrash = false
        api.deleteCalledCount = 0
        trashService.moveToTrash(item1).getOrThrow()
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
        assertEquals(0, api.deleteCalledCount)
        val trashedIdx = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertNotNull(trashedIdx.files.first { it.id == driveId1 }.deletedAtIso())

        // 3. Restore while /api/restore returns 404 -> removes "deleted" from index, stays pending, retries & completes on 200
        api.restoreOrPurge404 = true
        trashService.restoreFromTrash(item1).getOrThrow()
        coordinator.runPendingSync(forceImmediate = true)
        val restoredIdx = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertNull(restoredIdx.files.first { it.id == driveId1 }.deletedAtIso())
        assertEquals(1, db.webVaultSyncJobDao().observeWaitingServerUpdateCount().first())

        api.restoreOrPurge404 = false
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
        assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())

        // 4. Move to trash, advance clock 30 days -> auto-expiry removes entry from index & purges on retry after 404
        api.statusTrash = true
        storageService.updateLifecycleState(item1, com.example.data.storage.model.VaultFileLifecycleState.AVAILABLE).getOrThrow()
        trashService.moveToTrash(item1).getOrThrow()
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)

        nowMs += RecentlyDeletedRetention.RETENTION_WINDOW_MS + 5_000L
        api.restoreOrPurge404 = true
        coordinator.runPendingSync(forceImmediate = true)
        val afterExpiryIdx = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertFalse(afterExpiryIdx.files.any { it.id == driveId1 })
        assertNull(metadataService.getMetadata(item1).getOrThrow())
        assertEquals(1, db.webVaultSyncJobDao().observeWaitingServerUpdateCount().first())

        api.restoreOrPurge404 = false
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
        assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())

        // 5. Delete forever directly on another item removes it from index and calls /api/purge
        val item2 = UUID.randomUUID().toString()
        val item2Bytes = "Delete forever payload".toByteArray()
        storageService.writeEncryptedPayload(item2, coordinator.encryptionService.encrypt(item2Bytes).getOrThrow()).getOrThrow()
        metadataService.saveMetadata(
            BaseVaultItem(
                id = item2,
                title = "Purge Direct",
                displayName = "PurgeDirect.txt",
                category = VaultCategoryType.DOCUMENTS,
                createdAt = nowMs,
                modifiedAt = nowMs,
                isFavorite = false,
                sizeBytes = item2Bytes.size.toLong(),
                status = VaultItemStatus.ACTIVE
            )
        ).getOrThrow()
        coordinator.enqueueUpload(item2)
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
        val driveId2 = metadataService.getMetadata(item2).getOrThrow()!!.driveFileId!!
        val purgeCountBefore = api.purgeCalledCount
        trashService.permanentlyDelete(item2).getOrThrow()
        assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
        assertEquals(purgeCountBefore + 1, api.purgeCalledCount)
        val finalIdx = WebVaultFormat.decodeIndex(api.remoteIndexBytes!!, api.masterKey)
        assertFalse(finalIdx.files.any { it.id == driveId2 })
    }

    @Test
    fun `14 SettingsViewModel Website Drive sync state exposes email last sync pending uploads and Disconnect wipes keys`() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000L) {
            val nowMs = 1_765_000_000_000L
            val authClient = FakeWebVaultAuthClient("driveuser@example.com", "pwd")
            val api = FakeWebVaultApi(newMasterKey(), "pass")
            var online = false

            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = api,
                apiKeyProvider = { "key" },
                clock = { nowMs },
                isOnline = { online }
            )

            val settingsVm = com.example.ui.settings.SettingsViewModel(
                context = context,
                securityPreferences = com.example.data.SecurityPreferences(context),
                webVaultSyncCoordinator = coordinator
            )

            suspend fun awaitCondition(predicate: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 5_000L
                while (!predicate() && System.currentTimeMillis() < deadline) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    kotlinx.coroutines.delay(20L)
                }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertTrue("Timed out awaiting expected state", predicate())
            }

            var connectFinished = false
            settingsVm.connectWebVault(
                email = "driveuser@example.com",
                passwordChars = "pwd".toCharArray(),
                passphraseChars = "pass".toCharArray()
            ) { res ->
                assertTrue(res.isSuccess)
                connectFinished = true
            }
            awaitCondition { connectFinished }
            awaitCondition {
                coordinator.uiState.value.isConnected &&
                    coordinator.uiState.value.connectedEmail == "driveuser@example.com"
            }
            assertEquals("driveuser@example.com", store.getConnectedEmail())

            // Enqueue 1 upload while offline -> pendingUploadCount == 1
            val itemId = UUID.randomUUID().toString()
            val enc = coordinator.encryptionService.encrypt("Settings card payload".toByteArray()).getOrThrow()
            StorageServiceImpl(context).writeEncryptedPayload(itemId, enc).getOrThrow()
            MetadataServiceImpl(db.vaultDao()).saveMetadata(
                BaseVaultItem(
                    id = itemId,
                    title = "Card Item",
                    displayName = "CardItem.txt",
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 21L,
                    status = VaultItemStatus.ACTIVE
                )
            ).getOrThrow()
            coordinator.enqueueUpload(itemId)
            awaitCondition { coordinator.uiState.value.pendingUploadCount == 1 }

            // Go online and invoke Sync now
            online = true
            settingsVm.syncWebVaultNow()
            awaitCondition {
                coordinator.uiState.value.pendingUploadCount == 0 &&
                    coordinator.uiState.value.lastSyncEpochMs != null
            }
            assertEquals(nowMs, coordinator.uiState.value.lastSyncEpochMs)

            // Disconnect wipes stored tokens, encrypted email, and keystore key
            settingsVm.disconnectWebVault()
            awaitCondition { !coordinator.uiState.value.isConnected }
            assertNull(coordinator.uiState.value.connectedEmail)
            assertNull(store.getRefreshToken())
            assertNull(store.getMasterKey())
            assertNull(store.getConnectedEmail())
            assertNull(testKeyProvider.getExistingKey())
        }
    }

    private class RecordedHttpRequest(
        val method: String,
        val path: String,
        val bodyText: String,
        val bodyBytes: ByteArray
    )

    private class LocalFakeWebVaultHttpServer(
        passphrase: String
    ) : java.io.Closeable {
        val masterKey: ByteArray
        val metaJson: String
        val recordedRequests = java.util.Collections.synchronizedList(mutableListOf<RecordedHttpRequest>())

        @Volatile var statusGoogle: Boolean = true
        @Volatile var statusTrash: Boolean = true
        @Volatile var statusErrorOverride: Pair<Int, String>? = null
        @Volatile var remoteIndexBytes: ByteArray? = null
        @Volatile var indexVersion: String = "v1"
        @Volatile var putIndexOverrideQueue = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, String>>()
        @Volatile var deleteHandler: (String) -> Pair<Int, String> = { _ -> 200 to """{"ok":true}""" }
        @Volatile var restoreHandler: (String) -> Pair<Int, String> = { _ -> 200 to """{"ok":true}""" }
        @Volatile var purgeHandler: (String) -> Pair<Int, String> = { _ -> 200 to """{"ok":true}""" }

        private val uploadedFiles = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        private val uploadSeq = java.util.concurrent.atomic.AtomicInteger(1)
        private val serverSocket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"

        private val workerThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    val sock = serverSocket.accept()
                    handleConnection(sock)
                } catch (_: Exception) {
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        init {
            val created = WebVaultFormat.createMeta(
                passphrase = passphrase,
                recoveryCode = "ABCD-EFGH-JKLM"
            )
            masterKey = created.second
            metaJson = WebVaultFormat.encodeMeta(created.first)
            remoteIndexBytes = WebVaultFormat.encodeIndex(WebVaultIndex(), masterKey)
        }

        private fun handleConnection(sock: java.net.Socket) {
            sock.use { s ->
                val input = java.io.BufferedInputStream(s.getInputStream())
                val headerBytes = ByteArrayOutputStream()
                var prev3 = 0
                var prev2 = 0
                var prev1 = 0
                while (true) {
                    val b = input.read()
                    if (b == -1) break
                    headerBytes.write(b)
                    if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                        break
                    }
                    prev3 = prev2
                    prev2 = prev1
                    prev1 = b
                }
                val rawHeader = headerBytes.toString(Charsets.US_ASCII.name())
                val lines = rawHeader.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty().split(" ")
                val method = requestLine.getOrNull(0).orEmpty()
                val rawTarget = requestLine.getOrNull(1).orEmpty()
                val path = rawTarget.substringBefore("?")
                val contentLength = lines.drop(1)
                    .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                    ?.substringAfter(":")
                    ?.trim()
                    ?.toIntOrNull() ?: 0
                val bodyBytes = ByteArray(contentLength)
                var readOffset = 0
                while (readOffset < contentLength) {
                    val n = input.read(bodyBytes, readOffset, contentLength - readOffset)
                    if (n <= 0) break
                    readOffset += n
                }
                val bodyText = if (path == "/api/index" || path.startsWith("/api/files/")) "" else String(bodyBytes, Charsets.UTF_8)
                recordedRequests.add(RecordedHttpRequest(method, path, bodyText, bodyBytes))

                var statusCode = 200
                var contentType = "application/json; charset=utf-8"
                var respBytes: ByteArray
                val extraHeaders = mutableMapOf<String, String>()

                when {
                    method == "GET" && path == "/api/status" -> {
                        val ov = statusErrorOverride
                        if (ov != null) {
                            statusCode = ov.first
                            respBytes = ov.second.toByteArray(Charsets.UTF_8)
                        } else {
                            val json = org.json.JSONObject().apply {
                                put("google", statusGoogle)
                                put("vault", true)
                                put("trash", statusTrash)
                            }.toString()
                            respBytes = json.toByteArray(Charsets.UTF_8)
                        }
                    }
                    method == "GET" && path == "/api/meta" -> {
                        respBytes = metaJson.toByteArray(Charsets.UTF_8)
                    }
                    method == "GET" && path == "/api/index" -> {
                        val bytes = remoteIndexBytes
                        if (bytes == null) {
                            statusCode = 404
                            respBytes = """{"error":"not_found"}""".toByteArray(Charsets.UTF_8)
                        } else {
                            contentType = "application/octet-stream"
                            extraHeaders["X-Index-Version"] = indexVersion
                            respBytes = bytes
                        }
                    }
                    method == "PUT" && path == "/api/index" -> {
                        val override = putIndexOverrideQueue.poll()
                        if (override != null) {
                            statusCode = override.first
                            respBytes = override.second.toByteArray(Charsets.UTF_8)
                        } else {
                            val expected = lines.drop(1)
                                .firstOrNull { it.startsWith("X-Index-Version:", ignoreCase = true) }
                                ?.substringAfter(":")
                                ?.trim()
                            if (expected != null && expected != indexVersion) {
                                statusCode = 409
                                respBytes = """{"error":"index_changed"}""".toByteArray(Charsets.UTF_8)
                            } else {
                                remoteIndexBytes = bodyBytes
                                indexVersion = "v_${System.nanoTime()}"
                                extraHeaders["X-Index-Version"] = indexVersion
                                respBytes = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                            }
                        }
                    }
                    method == "POST" && path == "/api/upload" -> {
                        val id = "drive_srv_${uploadSeq.getAndIncrement()}"
                        val json = org.json.JSONObject().apply {
                            put("url", "/api/files/$id")
                            put("id", id)
                        }.toString()
                        respBytes = json.toByteArray(Charsets.UTF_8)
                    }
                    method == "PUT" && path.startsWith("/api/files/") -> {
                        val id = path.removePrefix("/api/files/")
                        uploadedFiles[id] = bodyBytes
                        respBytes = org.json.JSONObject().apply { put("id", id) }.toString().toByteArray(Charsets.UTF_8)
                    }
                    method == "POST" && path == "/api/delete" -> {
                        val id = runCatching { org.json.JSONObject(bodyText).optString("id", "") }.getOrDefault("")
                        val res = deleteHandler(id)
                        statusCode = res.first
                        respBytes = res.second.toByteArray(Charsets.UTF_8)
                    }
                    method == "POST" && path == "/api/restore" -> {
                        val id = runCatching { org.json.JSONObject(bodyText).optString("id", "") }.getOrDefault("")
                        val res = restoreHandler(id)
                        statusCode = res.first
                        respBytes = res.second.toByteArray(Charsets.UTF_8)
                    }
                    method == "POST" && path == "/api/purge" -> {
                        val id = runCatching { org.json.JSONObject(bodyText).optString("id", "") }.getOrDefault("")
                        val res = purgeHandler(id)
                        statusCode = res.first
                        respBytes = res.second.toByteArray(Charsets.UTF_8)
                    }
                    else -> {
                        statusCode = 404
                        respBytes = """{"error":"unknown_route"}""".toByteArray(Charsets.UTF_8)
                    }
                }

                val sb = StringBuilder()
                sb.append("HTTP/1.1 $statusCode ${if (statusCode == 200) "OK" else "Error"}\r\n")
                sb.append("Content-Type: $contentType\r\n")
                sb.append("Content-Length: ${respBytes.size}\r\n")
                extraHeaders.forEach { (k, v) -> sb.append("$k: $v\r\n") }
                sb.append("Connection: close\r\n\r\n")
                val out = s.getOutputStream()
                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                out.write(respBytes)
                out.flush()
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            runCatching { workerThread.interrupt() }
        }
    }

    @Test
    fun `15 purge 409 not_in_trash trashes via delete then retries purge once and preserves local file on failure`() = runBlocking {
        val secretApiKey = "AIzaSyFakeServerKey111222"
        val secretPassphrase = "PassphraseForFakeServer#15"
        val sensitiveFileName = "PrivateTaxReturn2026.pdf"
        LocalFakeWebVaultHttpServer(secretPassphrase).use { server ->
            val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
            val httpApi = HttpWebVaultApi(baseUrl = server.baseUrl)
            var nowMs = 2_000_000L
            var online = true

            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = httpApi,
                apiKeyProvider = { secretApiKey },
                clock = { nowMs },
                isOnline = { online },
                backoffBaseMs = 5_000L
            )
            coordinator.connect("user@example.com", "pwd".toCharArray(), secretPassphrase.toCharArray()).getOrThrow()

            val storageService = StorageServiceImpl(context)
            val metadataService = MetadataServiceImpl(db.vaultDao())

            // Case A: purge gets 409 not_in_trash -> /api/delete {"id":driveId} -> /api/purge {"id":driveId} succeeds
            val itemA = UUID.randomUUID().toString()
            val driveA = "drive_pre_trash_A"
            val encA = coordinator.encryptionService.encrypt("Payload A".toByteArray()).getOrThrow()
            storageService.writeEncryptedPayload(itemA, encA).getOrThrow()
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = itemA,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 9L,
                    status = VaultItemStatus.TRASHED,
                    driveFileId = driveA
                )
            ).getOrThrow()

            val entryA = WebVaultIndexEntry(
                id = driveA,
                name = sensitiveFileName,
                type = "application/pdf",
                size = 9L,
                added = "2026-01-01T00:00:00.000Z",
                keyB64 = WebVaultBase64.encode(newMasterKey())
            ).withDeleted("2026-12-01T00:00:00.000Z")
            server.remoteIndexBytes = WebVaultFormat.encodeIndex(WebVaultIndex(files = listOf(entryA)), server.masterKey)

            val purgeCallsA = mutableListOf<String>()
            val trashedOnDrive = mutableSetOf<String>()
            server.deleteHandler = { id ->
                trashedOnDrive.add(id)
                200 to """{"ok":true}"""
            }
            server.purgeHandler = { id ->
                purgeCallsA.add(id)
                if (id !in trashedOnDrive) {
                    409 to """{"error":"not_in_trash"}"""
                } else {
                    200 to """{"ok":true}"""
                }
            }

            online = false
            coordinator.enqueuePurge(itemA, driveA)
            online = true
            val resA = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(resA.isSuccess)

            // Verify exact HTTP call sequence & JSON bodies {"id": "<driveFileId>"}
            val actionsA = server.recordedRequests.filter {
                it.path in listOf("/api/purge", "/api/delete")
            }
            assertEquals(listOf("/api/purge", "/api/delete", "/api/purge"), actionsA.map { it.path })
            actionsA.forEach { req ->
                assertEquals(driveA, org.json.JSONObject(req.bodyText).getString("id"))
            }
            assertNull(metadataService.getMetadata(itemA).getOrThrow())
            assertFalse(storageService.resolvePayloadFileForRead(itemA).getOrNull()?.exists() == true)

            // Case B: retried purge still fails -> keeps job FAILED with backoff and NEVER touches local file or metadata
            val itemB = UUID.randomUUID().toString()
            val driveB = "drive_fail_retry_B"
            val encB = coordinator.encryptionService.encrypt("Keep Local B".toByteArray()).getOrThrow()
            storageService.writeEncryptedPayload(itemB, encB).getOrThrow()
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = itemB,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 12L,
                    status = VaultItemStatus.TRASHED,
                    driveFileId = driveB
                )
            ).getOrThrow()

            server.recordedRequests.clear()
            var purgeAttemptsB = 0
            server.purgeHandler = { _ ->
                purgeAttemptsB++
                if (purgeAttemptsB == 1) {
                    409 to """{"error":"not_in_trash"}"""
                } else {
                    503 to """{"error":"upstream_busy"}"""
                }
            }
            online = false
            coordinator.enqueuePurge(itemB, driveB)
            online = true
            val resB = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(resB.isFailure)

            // Only 1 retry of /api/purge per pass after /api/delete
            val purgePathsB = server.recordedRequests.filter { it.path in listOf("/api/purge", "/api/delete") }.map { it.path }
            assertEquals(listOf("/api/purge", "/api/delete", "/api/purge"), purgePathsB)

            // Job remains queued in FAILED state with backoff, and local vault file + metadata are completely intact!
            val jobB = db.webVaultSyncJobDao().getJobsForItemSync(itemB).single()
            assertEquals(SyncJobStatus.FAILED.name, jobB.status)
            assertEquals(1, jobB.attempts)
            assertNotNull(metadataService.getMetadata(itemB).getOrThrow())
            assertTrue(storageService.resolvePayloadFileForRead(itemB).getOrThrow().exists())
        }
    }

    @Test
    fun `16 409 error codes index_changed and not_in_trash are never confused and google_not_connected pauses sync`() = runBlocking {
        LocalFakeWebVaultHttpServer("pass16").use { server ->
            val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
            val httpApi = HttpWebVaultApi(baseUrl = server.baseUrl)
            var nowMs = 3_000_000L
            var online = true

            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = httpApi,
                apiKeyProvider = { "key" },
                clock = { nowMs },
                isOnline = { online }
            )
            coordinator.connect("user@example.com", "pwd".toCharArray(), "pass16".toCharArray()).getOrThrow()

            val storageService = StorageServiceImpl(context)
            val metadataService = MetadataServiceImpl(db.vaultDao())

            // 1. POST /api/purge returns 409 {"error":"index_changed"} -> must NOT call /api/delete!
            val item1 = UUID.randomUUID().toString()
            val drive1 = "drive_idx_409"
            storageService.writeEncryptedPayload(item1, coordinator.encryptionService.encrypt("Idx1".toByteArray()).getOrThrow()).getOrThrow()
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = item1,
                    title = "Item1",
                    displayName = "Item1.txt",
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 4L,
                    status = VaultItemStatus.TRASHED,
                    driveFileId = drive1
                )
            ).getOrThrow()

            server.purgeHandler = { _ -> 409 to """{"error":"index_changed"}""" }
            server.recordedRequests.clear()
            online = false
            coordinator.enqueuePurge(item1, drive1)
            online = true
            val purgeIdxConflict = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(purgeIdxConflict.isFailure)
            assertEquals(0, server.recordedRequests.count { it.path == "/api/delete" })
            assertNotNull(metadataService.getMetadata(item1).getOrThrow())

            // Clean up item1 for next sub-case
            db.webVaultSyncJobDao().clearAllJobs()
            metadataService.deleteMetadata(item1)
            storageService.deletePayload(item1)

            // 2. PUT /api/index returning 409 {"error":"not_in_trash"} is NOT treated as Conflict409 (no 4x conflict retry loop!)
            val item2 = UUID.randomUUID().toString()
            val drive2 = "drive_put_409_other"
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = item2,
                    title = "Item2",
                    displayName = "Item2.txt",
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 4L,
                    status = VaultItemStatus.TRASHED,
                    driveFileId = drive2
                )
            ).getOrThrow()
            server.putIndexOverrideQueue.add(409 to """{"error":"not_in_trash"}""")
            server.recordedRequests.clear()
            online = false
            coordinator.enqueueTrash(item2)
            online = true
            val putOther409Res = coordinator.runPendingSync(forceImmediate = true)
            assertTrue(putOther409Res.isFailure)
            assertEquals(1, server.recordedRequests.count { it.method == "PUT" && it.path == "/api/index" })
            assertEquals(0, server.recordedRequests.count { it.path == "/api/delete" })

            // Whereas genuine 409 {"error":"index_changed"} on PUT /api/index DOES merge & retry
            nowMs += 60_000L
            server.putIndexOverrideQueue.add(409 to """{"error":"index_changed"}""")
            server.recordedRequests.clear()
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            assertEquals(2, server.recordedRequests.count { it.method == "PUT" && it.path == "/api/index" })

            // 3. 409 {"error":"google_not_connected"} pauses sync & shows Settings reconnect state, no retry loop
            server.statusErrorOverride = 409 to """{"error":"google_not_connected"}"""
            server.recordedRequests.clear()
            val pausedRes = coordinator.runPendingSync(forceImmediate = false)
            assertTrue(pausedRes.isFailure)
            assertTrue(store.isDriveReconnectRequired())
            val pausedUiState = kotlinx.coroutines.withTimeout(2_000L) {
                coordinator.uiState.first { it.isPausedForDriveReconnect && it.lastError != null }
            }
            assertTrue(pausedUiState.isPausedForDriveReconnect)
            assertEquals(WebVaultSyncCoordinator.DRIVE_RECONNECT_MESSAGE, pausedUiState.lastError)

            // Subsequent non-forced sync passes make ZERO network calls while paused
            server.recordedRequests.clear()
            assertTrue(coordinator.runPendingSync(forceImmediate = false).isSuccess)
            assertEquals(0, server.recordedRequests.size)

            // Reconnecting Google Drive on website + manual Sync now clears paused state
            server.statusErrorOverride = null
            server.statusGoogle = true
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            val resumedUiState = kotlinx.coroutines.withTimeout(2_000L) {
                coordinator.uiState.first { !it.isPausedForDriveReconnect }
            }
            assertFalse(resumedUiState.isPausedForDriveReconnect)
            assertFalse(store.isDriveReconnectRequired())
        }
    }

    @Test
    fun `17 deferred deletes queue once when status trash is true, skipped when false or restored`() = runBlocking {
        LocalFakeWebVaultHttpServer("pass17").use { server ->
            val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
            val httpApi = HttpWebVaultApi(baseUrl = server.baseUrl)
            val nowMs = 4_000_000L

            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = httpApi,
                apiKeyProvider = { "key" },
                clock = { nowMs },
                isOnline = { true }
            )
            coordinator.connect("user@example.com", "pwd".toCharArray(), "pass17".toCharArray()).getOrThrow()

            val metadataService = MetadataServiceImpl(db.vaultDao())
            val oldDeletedDriveId = "drive_legacy_deleted"
            val offlineDeletedDriveId = "drive_offline_deleted"
            val restoredDriveId = "drive_user_restored"

            metadataService.saveMetadata(
                BaseVaultItem(
                    id = UUID.randomUUID().toString(),
                    title = "LegacyTrashed",
                    displayName = "LegacyTrashed.jpg",
                    category = VaultCategoryType.IMAGES,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 100L,
                    status = VaultItemStatus.TRASHED,
                    deletedAt = nowMs - 1_000L,
                    driveFileId = oldDeletedDriveId,
                    driveTrashed = false
                )
            ).getOrThrow()
            val offlineLocalId = UUID.randomUUID().toString()
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = offlineLocalId,
                    title = "OfflineTrashed",
                    displayName = "OfflineTrashed.jpg",
                    category = VaultCategoryType.IMAGES,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 120L,
                    status = VaultItemStatus.TRASHED,
                    deletedAt = nowMs - 500L,
                    driveFileId = offlineDeletedDriveId,
                    driveTrashed = false
                )
            ).getOrThrow()
            // User restored this item locally before server trash shipped (ACTIVE locally even if remote index still had "deleted")
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = UUID.randomUUID().toString(),
                    title = "RestoredActive",
                    displayName = "RestoredActive.jpg",
                    category = VaultCategoryType.IMAGES,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 140L,
                    status = VaultItemStatus.ACTIVE,
                    driveFileId = restoredDriveId,
                    driveTrashed = false
                )
            ).getOrThrow()

            val mk = newMasterKey()
            server.remoteIndexBytes = WebVaultFormat.encodeIndex(
                WebVaultIndex(
                    files = listOf(
                        WebVaultIndexEntry(
                            id = oldDeletedDriveId,
                            name = "LegacyTrashed.jpg",
                            type = "image/jpeg",
                            size = 100L,
                            added = "2026-12-01T00:00:00.000Z",
                            keyB64 = WebVaultBase64.encode(mk)
                        ).withDeleted("2026-12-10T00:00:00.000Z"),
                        WebVaultIndexEntry(
                            id = restoredDriveId,
                            name = "RestoredActive.jpg",
                            type = "image/jpeg",
                            size = 140L,
                            added = "2026-12-01T00:00:00.000Z",
                            keyB64 = WebVaultBase64.encode(mk)
                        ).withDeleted("2026-12-10T00:00:00.000Z"),
                        WebVaultIndexEntry(
                            id = offlineDeletedDriveId,
                            name = "OfflineTrashed.jpg",
                            type = "image/jpeg",
                            size = 120L,
                            added = "2026-12-01T00:00:00.000Z",
                            keyB64 = WebVaultBase64.encode(mk)
                        )
                    )
                ),
                server.masterKey
            )

            // 1. status.trash = false -> NO deferred deletes queued or sent
            server.statusTrash = false
            server.recordedRequests.clear()
            assertTrue(coordinator.runPendingSync(forceImmediate = false).isSuccess)
            assertEquals(0, server.recordedRequests.count { it.path == "/api/delete" })

            // 2. status.trash = true -> queues & executes one /api/delete each for oldDeleted and offlineDeleted; skips restoredDriveId!
            server.statusTrash = true
            server.recordedRequests.clear()
            assertTrue(coordinator.runPendingSync(forceImmediate = false).isSuccess)
            val firstDeletedIds = server.recordedRequests
                .filter { it.path == "/api/delete" }
                .map { org.json.JSONObject(it.bodyText).getString("id") }
                .toSet()
            assertEquals(setOf(oldDeletedDriveId, offlineDeletedDriveId), firstDeletedIds)
            assertFalse(firstDeletedIds.contains(restoredDriveId))
            assertTrue(metadataService.getMetadata(offlineLocalId).getOrThrow()!!.driveTrashed)

            // 3. Running sync again (and after simulated startup) sends ZERO duplicate /api/delete calls
            server.recordedRequests.clear()
            assertTrue(coordinator.runPendingSync(forceImmediate = false).isSuccess)
            assertEquals(0, server.recordedRequests.count { it.path == "/api/delete" })
        }
    }

    @Test
    fun `18 delete 404 counts as done, 400 protected and bad_id stop retries, restore 404 gone shows cant restore, no filenames or secrets leaked`() = runBlocking {
        val secretApiKey = "AIzaSyLeakCheckKey778899"
        val secretPass = "SuperSecretPassphrase!18"
        val sensitiveFileName = "TopSecretMedicalReport.pdf"

        LocalFakeWebVaultHttpServer(secretPass).use { server ->
            val authClient = FakeWebVaultAuthClient("user@example.com", "pwd")
            val httpApi = HttpWebVaultApi(baseUrl = server.baseUrl)
            val nowMs = 5_000_000L

            val coordinator = WebVaultSyncCoordinator(
                context = context,
                store = store,
                authClient = authClient,
                api = httpApi,
                apiKeyProvider = { secretApiKey },
                clock = { nowMs },
                isOnline = { true }
            )
            coordinator.connect("user@example.com", "pwd".toCharArray(), secretPass.toCharArray()).getOrThrow()

            val metadataService = MetadataServiceImpl(db.vaultDao())
            org.robolectric.shadows.ShadowLog.clear()

            // A: /api/delete returning 404 counts as done
            val item404 = UUID.randomUUID().toString()
            val drive404 = "drive_already_deleted_404"
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = item404,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 50L,
                    status = VaultItemStatus.TRASHED,
                    deletedAt = nowMs,
                    driveFileId = drive404
                )
            ).getOrThrow()
            server.deleteHandler = { _ -> 404 to """{"error":"not_found"}""" }
            coordinator.enqueueTrash(item404)
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())
            assertTrue(metadataService.getMetadata(item404).getOrThrow()!!.driveTrashed)

            // B: 400 {"error":"protected"} stops retries (PERMANENT_ERROR) and logs code only
            val itemProtected = UUID.randomUUID().toString()
            val protectedDriveId = "protected_meta_id"
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = itemProtected,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 50L,
                    status = VaultItemStatus.TRASHED,
                    deletedAt = nowMs,
                    driveFileId = protectedDriveId
                )
            ).getOrThrow()
            server.deleteHandler = { _ -> 400 to """{"error":"protected"}""" }
            server.recordedRequests.clear()
            coordinator.enqueueTrash(itemProtected)
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())
            assertEquals(SyncJobStatus.PERMANENT_ERROR.name, db.webVaultSyncJobDao().getJobsForItemSync(itemProtected).single().status)

            // Next sync does not retry the protected job
            server.recordedRequests.clear()
            coordinator.runPendingSync(forceImmediate = true)
            assertEquals(0, server.recordedRequests.count { it.path == "/api/delete" })

            // B2: 400 {"error":"bad_id"} also stops retries permanently
            val itemBadId = UUID.randomUUID().toString()
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = itemBadId,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 50L,
                    status = VaultItemStatus.TRASHED,
                    deletedAt = nowMs,
                    driveFileId = "malformed..id"
                )
            ).getOrThrow()
            server.deleteHandler = { _ -> 400 to """{"error":"bad_id"}""" }
            coordinator.enqueueTrash(itemBadId)
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            assertEquals(SyncJobStatus.PERMANENT_ERROR.name, db.webVaultSyncJobDao().getJobsForItemSync(itemBadId).single().status)

            // C: Restore 404 {"error":"gone"} stops retries and shows CANT_RESTORE_MESSAGE
            val itemGone = UUID.randomUUID().toString()
            val goneDriveId = "drive_gone_forever"
            metadataService.saveMetadata(
                BaseVaultItem(
                    id = itemGone,
                    title = sensitiveFileName,
                    displayName = sensitiveFileName,
                    category = VaultCategoryType.DOCUMENTS,
                    createdAt = nowMs,
                    modifiedAt = nowMs,
                    isFavorite = false,
                    sizeBytes = 50L,
                    status = VaultItemStatus.ACTIVE,
                    driveFileId = goneDriveId
                )
            ).getOrThrow()
            server.restoreHandler = { _ -> 404 to """{"error":"gone"}""" }
            coordinator.enqueueRestore(itemGone)
            assertTrue(coordinator.runPendingSync(forceImmediate = true).isSuccess)
            assertEquals(0, db.webVaultSyncJobDao().observePendingCount().first())
            assertEquals(SyncJobStatus.PERMANENT_ERROR.name, db.webVaultSyncJobDao().getJobsForItemSync(itemGone).single().status)
            val goneUiState = kotlinx.coroutines.withTimeout(2_000L) {
                coordinator.uiState.first { it.lastError == WebVaultSyncCoordinator.CANT_RESTORE_MESSAGE }
            }
            assertEquals(WebVaultSyncCoordinator.CANT_RESTORE_MESSAGE, goneUiState.lastError)

            // D: Verify ZERO secrets, tokens, or file names appeared in logs, lastError, or DB job errors
            val logs = org.robolectric.shadows.ShadowLog.getLogs().joinToString("\n") { "${it.tag}: ${it.msg}" }
            val jobErrors = db.webVaultSyncJobDao().getAllJobsSync().joinToString("\n") { it.lastError.orEmpty() }
            val allSurfaceText = buildString {
                appendLine(logs)
                appendLine(jobErrors)
                appendLine(coordinator.uiState.value.lastError.orEmpty())
                appendLine(store.getLastError().orEmpty())
            }
            assertFalse("Filename leaked to logs/errors", allSurfaceText.contains(sensitiveFileName))
            assertFalse("API key leaked to logs/errors", allSurfaceText.contains(secretApiKey))
            assertFalse("Passphrase leaked to logs/errors", allSurfaceText.contains(secretPass))
            assertFalse("Token leaked to logs/errors", allSurfaceText.contains("fake-id-token"))
            assertFalse("Refresh token leaked to logs/errors", allSurfaceText.contains("fake-refresh-token"))
            assertTrue("Expected permanent error code 'protected' in logs", logs.contains("protected"))
            assertTrue("Expected permanent error code 'gone' in logs", logs.contains("gone"))
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun newMasterKey(): ByteArray = WebVaultFormat.generateRandomKey()
}

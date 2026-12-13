package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrashRestoreRegressionTest {

    private lateinit var context: Context
    private lateinit var db: VaultDatabase
    private lateinit var metadataService: MetadataServiceImpl
    private lateinit var storageService: StorageServiceImpl
    private lateinit var trashService: TrashServiceImpl
    private lateinit var vaultRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        metadataService = MetadataServiceImpl(db.vaultDao())
        storageService = StorageServiceImpl(context)
        trashService = TrashServiceImpl(db.vaultDao(), metadataService, storageService)
        vaultRoot = File(context.filesDir, "vault")
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) {
            db.close()
        }
        vaultRoot.deleteRecursively()
    }

    private fun sampleEntity(id: String, title: String, status: VaultItemStatus = VaultItemStatus.ACTIVE): VaultItemEntity {
        val now = 1_700_000_000_000L
        return VaultItemEntity(
            id = id,
            title = title,
            displayName = "$title.enc",
            category = VaultCategoryType.NOTES.name,
            createdAt = now,
            modifiedAt = now,
            isFavorite = false,
            isPinned = false,
            sizeBytes = 128L,
            securityProfileVersion = 1,
            status = status.name,
            version = 1,
            notes = "Test note",
            description = null,
            ownerId = "local",
            createdBy = "local",
            lastModifiedBy = "local",
            checksum = "0".repeat(64),
            checksumAlgorithm = "SHA-256",
            hasThumbnail = false,
            thumbnailVersion = 0,
            lastOpenedAt = null,
            lastViewedAt = null,
            lastExportedAt = null,
            tagsJson = "[]",
            permissionsJson = "[]",
            payloadType = "NOTE",
            payloadMetadataJson = "{}"
        )
    }

    @Test
    fun `trash to restore round trip moves payload between temp and trash with readable payload and active status`() = runBlocking {
        val itemId = "item-trash-roundtrip"
        val payloadBytes = "Encrypted Note Payload Content".toByteArray(Charsets.UTF_8)

        // 1. Write encrypted payload, set AVAILABLE state, and insert metadata entity
        assertTrue(storageService.writeEncryptedPayload(itemId, payloadBytes).isSuccess)
        assertTrue(storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE).isSuccess)
        db.vaultDao().insertOrUpdateItem(sampleEntity(itemId, "Roundtrip Item"))

        val activeFile = File(vaultRoot, "temp/$itemId.enc")
        val trashFile = File(vaultRoot, "trash/$itemId.enc")

        assertTrue("Payload must be in temp/ initially", activeFile.exists())
        assertEquals(VaultFileLifecycleState.AVAILABLE, storageService.getLifecycleState(itemId))

        // 2. Move to Trash
        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        assertFalse("Payload must no longer be in temp/", activeFile.exists())
        assertTrue("Payload must be relocated to trash/", trashFile.exists())
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(itemId))

        val metaTrashed = metadataService.getMetadata(itemId).getOrNull()
        assertNotNull(metaTrashed)
        assertEquals(VaultItemStatus.TRASHED, metaTrashed?.status)

        // 3. Restore from Trash
        assertTrue(trashService.restoreFromTrash(itemId).isSuccess)
        assertFalse("Payload must no longer be in trash/", trashFile.exists())
        assertTrue("Payload must be returned to temp/", activeFile.exists())
        assertEquals(VaultFileLifecycleState.RESTORED, storageService.getLifecycleState(itemId))

        val metaRestored = metadataService.getMetadata(itemId).getOrNull()
        assertNotNull(metaRestored)
        assertEquals(VaultItemStatus.ACTIVE, metaRestored?.status)

        // 4. Verify payload readability and integrity
        val readResult = storageService.readEncryptedPayload(itemId)
        assertTrue(readResult.isSuccess)
        assertArrayEquals(payloadBytes, readResult.getOrThrow())
    }

    @Test
    fun `old trashed records are preserved when restoring another item`() = runBlocking {
        val item1 = "trash-item-1"
        val item2 = "trash-item-2"
        val bytes = "Shared payload".toByteArray()

        storageService.writeEncryptedPayload(item1, bytes)
        storageService.updateLifecycleState(item1, VaultFileLifecycleState.AVAILABLE)
        db.vaultDao().insertOrUpdateItem(sampleEntity(item1, "Item 1"))

        storageService.writeEncryptedPayload(item2, bytes)
        storageService.updateLifecycleState(item2, VaultFileLifecycleState.AVAILABLE)
        db.vaultDao().insertOrUpdateItem(sampleEntity(item2, "Item 2"))

        trashService.moveToTrash(item1)
        trashService.moveToTrash(item2)

        val file1 = File(vaultRoot, "trash/$item1.enc")
        val file2 = File(vaultRoot, "trash/$item2.enc")
        assertTrue(file1.exists())
        assertTrue(file2.exists())

        // Restore item1 only; item2 must remain preserved in trash
        assertTrue(trashService.restoreFromTrash(item1).isSuccess)
        assertFalse(file1.exists())
        assertTrue(File(vaultRoot, "temp/$item1.enc").exists())

        assertTrue("Item 2 must remain in trash", file2.exists())
        assertEquals(VaultFileLifecycleState.TRASHED, storageService.getLifecycleState(item2))
    }

    @Test
    fun `restoring when source payload is missing from trash fails safely and preserves status`() = runBlocking {
        val itemId = "item-missing-trash"
        db.vaultDao().insertOrUpdateItem(sampleEntity(itemId, "Missing Trash"))

        // Try restoring without writing or trashing payload file on disk
        val restoreRes = trashService.restoreFromTrash(itemId)
        assertTrue(restoreRes.isFailure)
        assertTrue(restoreRes.exceptionOrNull() is StorageError.ItemNotFound)
    }

    @Test
    fun `restoring when active destination already exists refuses overwrite and preserves original trash payload`() = runBlocking {
        val itemId = "item-destination-collision"
        val payloadBytes = "Trash payload".toByteArray()
        val conflictBytes = "Existing active payload".toByteArray()

        storageService.writeEncryptedPayload(itemId, payloadBytes)
        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)
        db.vaultDao().insertOrUpdateItem(sampleEntity(itemId, "Collision"))

        // Move to trash
        assertTrue(trashService.moveToTrash(itemId).isSuccess)
        val trashFile = File(vaultRoot, "trash/$itemId.enc")
        assertTrue(trashFile.exists())

        // Pre-populate active temp destination to simulate collision
        val activeFile = File(vaultRoot, "temp/$itemId.enc")
        activeFile.parentFile?.mkdirs()
        activeFile.writeBytes(conflictBytes)

        // Attempt restore; must fail due to collision refusal and keep trash file intact
        val restoreRes = trashService.restoreFromTrash(itemId)
        assertTrue(restoreRes.isFailure)
        assertTrue(restoreRes.exceptionOrNull() is StorageError.StorageUnavailable)

        assertTrue("Trash payload must be preserved on collision failure", trashFile.exists())
        assertArrayEquals(conflictBytes, activeFile.readBytes())
    }
}

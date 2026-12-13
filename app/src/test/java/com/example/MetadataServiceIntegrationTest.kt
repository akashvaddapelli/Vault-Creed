package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.*
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.MetadataServiceImpl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MetadataServiceIntegrationTest {

    private lateinit var db: VaultDatabase
    private lateinit var metadataService: MetadataServiceImpl

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        metadataService = MetadataServiceImpl(db.vaultDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `image favorite update preserves image payload metadata`() = runTest {
        val item = BaseVaultItem(
            id = "img-service-1",
            title = "Sunset Photo",
            category = VaultCategoryType.IMAGES,
            isFavorite = false,
            sizeBytes = 4096L,
            checksum = "sha256imagehash"
        )
        val payload = VaultItemPayload.Image(
            metadata = item,
            width = 3840,
            height = 2160,
            mimeType = "image/jpeg"
        )
        metadataService.saveMetadataWithPayload(payload)

        // Invoke MetadataServiceImpl.updateMetadata() directly
        val result = metadataService.updateMetadata("img-service-1") { it.copy(isFavorite = true) }
        assertTrue(result.isSuccess)

        // Read resulting database entity via service
        val retrieved = metadataService.getPayload("img-service-1").getOrNull()
        assertTrue(retrieved is VaultItemPayload.Image)
        val img = retrieved as VaultItemPayload.Image
        assertTrue(img.metadata.isFavorite)
        assertEquals("Sunset Photo", img.metadata.title)
        assertEquals(4096L, img.metadata.sizeBytes)
        assertEquals("sha256imagehash", img.metadata.checksum)
        assertEquals(3840, img.width)
        assertEquals(2160, img.height)
        assertEquals("image/jpeg", img.mimeType)
    }

    @Test
    fun `video title update preserves video payload metadata`() = runTest {
        val item = BaseVaultItem(id = "vid-service-1", title = "Old Title", category = VaultCategoryType.VIDEOS)
        val payload = VaultItemPayload.Video(metadata = item, durationMs = 120000L, width = 1920, height = 1080, codecPlaceholder = "h264")
        metadataService.saveMetadataWithPayload(payload)

        metadataService.updateMetadata("vid-service-1") { it.copy(title = "New Video Title") }

        val retrieved = metadataService.getPayload("vid-service-1").getOrNull() as VaultItemPayload.Video
        assertEquals("New Video Title", retrieved.metadata.title)
        assertEquals(120000L, retrieved.durationMs)
        assertEquals(1920, retrieved.width)
        assertEquals(1080, retrieved.height)
        assertEquals("h264", retrieved.codecPlaceholder)
    }

    @Test
    fun `document metadata update preserves document payload metadata`() = runTest {
        val item = BaseVaultItem(id = "doc-service-1", title = "Contract", category = VaultCategoryType.DOCUMENTS)
        val payload = VaultItemPayload.Document(metadata = item, documentType = DocumentType.PDF, pageCount = 10, extension = "pdf")
        metadataService.saveMetadataWithPayload(payload)

        metadataService.updateMetadata("doc-service-1") { it.copy(isPinned = true) }

        val retrieved = metadataService.getPayload("doc-service-1").getOrNull() as VaultItemPayload.Document
        assertTrue(retrieved.metadata.isPinned)
        assertEquals(DocumentType.PDF, retrieved.documentType)
        assertEquals(10, retrieved.pageCount)
        assertEquals("pdf", retrieved.extension)
    }

    @Test
    fun `password pin update preserves password payload metadata`() = runTest {
        val item = BaseVaultItem(id = "pwd-service-1", title = "Email Account", category = VaultCategoryType.PASSWORDS)
        val payload = VaultItemPayload.Password(metadata = item, websiteUrl = "https://mail.com", username = "myuser")
        metadataService.saveMetadataWithPayload(payload)

        metadataService.updateMetadata("pwd-service-1") { it.copy(isPinned = true) }

        val retrieved = metadataService.getPayload("pwd-service-1").getOrNull() as VaultItemPayload.Password
        assertTrue(retrieved.metadata.isPinned)
        assertEquals("https://mail.com", retrieved.websiteUrl)
        assertEquals("myuser", retrieved.username)
    }

    @Test
    fun `note last-opened update preserves note payload metadata`() = runTest {
        val item = BaseVaultItem(id = "note-service-1", title = "Ideas", category = VaultCategoryType.NOTES)
        val payload = VaultItemPayload.Note(metadata = item, encryptedContentRef = "note_ref_999", characterCount = 500)
        metadataService.saveMetadataWithPayload(payload)

        metadataService.updateMetadata("note-service-1") { it.copy(lastOpenedAt = 987654321L) }

        val retrieved = metadataService.getPayload("note-service-1").getOrNull() as VaultItemPayload.Note
        assertEquals(987654321L, retrieved.metadata.lastOpenedAt)
        assertEquals("note_ref_999", retrieved.encryptedContentRef)
        assertEquals(500, retrieved.characterCount)
    }

    @Test
    fun `email metadata update preserves email payload metadata`() = runTest {
        val item = BaseVaultItem(id = "email-service-1", title = "Personal Mail", category = VaultCategoryType.EMAILS)
        val payload = VaultItemPayload.Email(metadata = item, emailAddress = "user@gmail.com", provider = "Google")
        metadataService.saveMetadataWithPayload(payload)

        metadataService.updateMetadata("email-service-1") { it.copy(notes = "Important notes") }

        val retrieved = metadataService.getPayload("email-service-1").getOrNull() as VaultItemPayload.Email
        assertEquals("Important notes", retrieved.metadata.notes)
        assertEquals("user@gmail.com", retrieved.emailAddress)
        assertEquals("Google", retrieved.provider)
    }

    @Test
    fun `failed update returns failure without corrupting existing records`() = runTest {
        val item = BaseVaultItem(id = "img-fail-1", title = "Photo", category = VaultCategoryType.IMAGES)
        val payload = VaultItemPayload.Image(metadata = item, width = 800, height = 600)
        metadataService.saveMetadataWithPayload(payload)

        // Attempt updating non-existent item ID
        val result = metadataService.updateMetadata("non-existent-id") { it.copy(title = "New Title") }
        assertTrue(result.isFailure)

        // Verify existing record remains completely untouched
        val retrieved = metadataService.getPayload("img-fail-1").getOrNull() as VaultItemPayload.Image
        assertEquals("Photo", retrieved.metadata.title)
        assertEquals(800, retrieved.width)
    }
}

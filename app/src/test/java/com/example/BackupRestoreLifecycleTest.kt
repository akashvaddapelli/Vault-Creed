package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.ui.settings.BackupRestoreError
import com.example.ui.settings.BackupRestoreManager
import com.example.ui.settings.SettingsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupRestoreLifecycleTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    private fun resetVaultDatabaseSingleton() {
        val field = VaultDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val existing = field.get(null) as? VaultDatabase
        if (existing != null && existing.isOpen) {
            existing.close()
        }
        field.set(null, null)
    }

    private fun sampleEntity(id: String, title: String): VaultItemEntity {
        val now = 1_700_000_000_000L
        return VaultItemEntity(
            id = id,
            title = title,
            displayName = "$title.bin",
            category = VaultCategoryType.VIDEOS.name,
            createdAt = now,
            modifiedAt = now,
            isFavorite = false,
            isPinned = false,
            sizeBytes = 1024L,
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "Personal",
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
            payloadType = "VIDEO",
            payloadMetadataJson = "{}"
        )
    }

    private fun writeIncompressiblePseudoRandomFile(target: File, totalBytes: Long, seed: Long): String {
        target.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(64 * 1024)
        var state = seed
        var remaining = totalBytes
        FileOutputStream(target).use { out ->
            while (remaining > 0L) {
                val count = minOf(chunk.size.toLong(), remaining).toInt()
                var i = 0
                while (i < count) {
                    state = state * 6364136223846793005L + 1442695040888963407L
                    var x = state
                    var b = 0
                    while (b < 8 && i < count) {
                        chunk[i++] = (x and 0xFFL).toByte()
                        x = x ushr 8
                        b++
                    }
                }
                out.write(chunk, 0, count)
                digest.update(chunk, 0, count)
                remaining -= count
            }
            out.flush()
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun assertNoTempRemnants() {
        val protectedRestoreStaging = BackupRestoreManager.resolveRestoreStagingParent(context)
        val protectedLeftovers = protectedRestoreStaging.listFiles()?.toList().orEmpty()
        assertTrue("Expected empty protected restore_staging, found $protectedLeftovers", protectedLeftovers.isEmpty())

        val protectedExportStaging = BackupRestoreManager.resolveExportStagingParent(context)
        val protectedExportLeftovers = protectedExportStaging.listFiles()?.toList().orEmpty()
        assertTrue("Expected empty protected export staging, found $protectedExportLeftovers", protectedExportLeftovers.isEmpty())

        val stagingParent = File(context.cacheDir, "restore_staging")
        val stagingLeftovers = stagingParent.listFiles()?.toList().orEmpty()
        assertTrue("Expected empty cache restore_staging, found $stagingLeftovers", stagingLeftovers.isEmpty())

        val exportTemps = context.cacheDir.listFiles { _, name ->
            name.startsWith("backup_export_") || name == "backup_temp.zip"
        }?.toList().orEmpty()
        assertTrue("Expected no leftover export temp zips, found $exportTemps", exportTemps.isEmpty())
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetVaultDatabaseSingleton()
        context = ApplicationProvider.getApplicationContext()
        workDir = File(context.cacheDir, "b3_b16_lifecycle_${System.nanoTime()}").apply { mkdirs() }
        File(context.cacheDir, "restore_staging").deleteRecursively()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    @After
    fun tearDown() {
        resetVaultDatabaseSingleton()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
        workDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `production exportBackup and importBackup round trip restores Room records nested files and fresh AuditLogDao cleanly`() = runBlocking {
        val initialDb = VaultDatabase.getInstance(context)
        initialDb.vaultDao().insertOrUpdateItem(sampleEntity("item-restored-1", "Restored Synthetic Video"))
        val videoFile = File(context.filesDir, "vault/videos/item-restored-1.enc").apply {
            parentFile?.mkdirs()
            writeBytes("synthetic-encrypted-video-bytes".toByteArray())
        }
        val nestedDoc = File(context.filesDir, "vault/documents/nested/tax.enc").apply {
            parentFile?.mkdirs()
            writeBytes("synthetic-nested-document-bytes".toByteArray())
        }

        val viewModel = SettingsViewModel.Factory(context).create(SettingsViewModel::class.java)
        val backupFile = File(workDir, "prod_roundtrip.zip")

        val exportDone = CompletableDeferred<Result<Unit>>()
        viewModel.exportBackup("ProdPass!2026", backupFile) { exportDone.complete(it) }
        assertTrue("exportBackup must succeed", exportDone.await().isSuccess)
        assertTrue(backupFile.exists())

        // Mutate live DB and live vault files after export to prove restore actually replaces state
        initialDb.vaultDao().deleteItemById("item-restored-1")
        initialDb.vaultDao().insertOrUpdateItem(sampleEntity("item-post-export-only", "Stale Post Export Item"))
        videoFile.delete()
        nestedDoc.delete()
        val postExportFile = File(context.filesDir, "vault/temp/post_export_only.enc").apply {
            parentFile?.mkdirs()
            writeText("SHOULD_BE_REPLACED")
        }

        val importDone = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("ProdPass!2026", backupFile) { importDone.complete(it) }
        val importResult = importDone.await()
        assertTrue("importBackup failed: ${importResult.exceptionOrNull()}", importResult.isSuccess)

        val reopenedDb = VaultDatabase.getInstance(context)
        assertTrue("Reopened VaultDatabase must be open", reopenedDb.isOpen)

        val restoredItems = reopenedDb.vaultDao().getAllItemsSync()
        assertEquals(1, restoredItems.size)
        assertEquals("item-restored-1", restoredItems.first().id)
        assertEquals("Restored Synthetic Video", restoredItems.first().title)

        assertArrayEquals(
            "synthetic-encrypted-video-bytes".toByteArray(),
            File(context.filesDir, "vault/videos/item-restored-1.enc").readBytes()
        )
        assertArrayEquals(
            "synthetic-nested-document-bytes".toByteArray(),
            File(context.filesDir, "vault/documents/nested/tax.enc").readBytes()
        )
        assertFalse("Stale post-export vault file must be cleaned up on restore", postExportFile.exists())

        val auditLogs = reopenedDb.auditLogDao().getAuditLogs(20).first()
        assertTrue(
            "Fresh AuditLogDao must log ITEM_RESTORED after Room reopen",
            auditLogs.any { it.eventType == AuditEventType.ITEM_RESTORED.name }
        )
        assertNoTempRemnants()
    }

    @Test
    fun `large media backup exceeding old 64 MiB entry and 100 MiB archive caps round trips via production export and import`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("large-video-1", "Large Synthetic 70MiB Video"))

        val largeEntry1 = File(context.filesDir, "vault/videos/large_video_70mib.enc")
        val largeEntry2 = File(context.filesDir, "vault/videos/large_video_36mib.enc")
        val hash1 = writeIncompressiblePseudoRandomFile(largeEntry1, 70L * 1024L * 1024L, seed = 101L)
        val hash2 = writeIncompressiblePseudoRandomFile(largeEntry2, 36L * 1024L * 1024L, seed = 202L)

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val plainLargeBackup = File(workDir, "large_media_plain_backup.zip")

        // 1. Plaintext >100 MiB archive (with 70 MiB entry > old 64 MiB cap) streams & restores cleanly
        val exportPlainDone = CompletableDeferred<Result<Unit>>()
        viewModel.exportBackup("", plainLargeBackup) { exportPlainDone.complete(it) }
        val exportPlainResult = exportPlainDone.await()
        assertTrue("Large plaintext media export failed: ${exportPlainResult.exceptionOrNull()}", exportPlainResult.isSuccess)
        assertTrue(
            "Incompressible 106 MiB plaintext media backup should exceed legacy 100 MiB cap, was ${plainLargeBackup.length()}",
            plainLargeBackup.length() > 100L * 1024L * 1024L
        )

        db.vaultDao().deleteItemById("large-video-1")
        largeEntry1.delete()
        largeEntry2.delete()

        val importPlainDone = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("", plainLargeBackup) { importPlainDone.complete(it) }
        val importPlainResult = importPlainDone.await()
        assertTrue("Large plaintext media import failed: ${importPlainResult.exceptionOrNull()}", importPlainResult.isSuccess)

        val reopenedPlainDb = VaultDatabase.getInstance(context)
        assertEquals(listOf("large-video-1"), reopenedPlainDb.vaultDao().getAllItemsSync().map { it.id })
        assertEquals(70L * 1024L * 1024L, largeEntry1.length())
        assertEquals(36L * 1024L * 1024L, largeEntry2.length())
        assertEquals(hash1, sha256File(largeEntry1))
        assertEquals(hash2, sha256File(largeEntry2))

        // 2. Password-protected archive with a single 70 MiB entry (> old 64 MiB cap) also round-trips cleanly
        largeEntry2.delete()
        val enc70Backup = File(workDir, "large_media_70mib_enc.zip")
        val exportEnc70Done = CompletableDeferred<Result<Unit>>()
        viewModel.exportBackup("LargeMediaPass!9", enc70Backup) { exportEnc70Done.complete(it) }
        val exportEnc70Result = exportEnc70Done.await()
        assertTrue("Large 70 MiB encrypted export failed: ${exportEnc70Result.exceptionOrNull()}", exportEnc70Result.isSuccess)
        assertTrue(enc70Backup.length() > 70L * 1024L * 1024L)

        reopenedPlainDb.vaultDao().deleteItemById("large-video-1")
        largeEntry1.delete()

        val importEnc70Done = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("LargeMediaPass!9", enc70Backup) { importEnc70Done.complete(it) }
        val importEnc70Result = importEnc70Done.await()
        assertTrue("Large 70 MiB encrypted import failed: ${importEnc70Result.exceptionOrNull()}", importEnc70Result.isSuccess)

        val reopenedEncDb = VaultDatabase.getInstance(context)
        assertEquals(listOf("large-video-1"), reopenedEncDb.vaultDao().getAllItemsSync().map { it.id })
        assertEquals(70L * 1024L * 1024L, largeEntry1.length())
        assertEquals(hash1, sha256File(largeEntry1))
        assertNoTempRemnants()
    }

    @Test
    fun `plaintext and legacy 10000 iteration encrypted backups restore cleanly while tampered archive rejects before Room close`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("plain-item", "Plaintext Roundtrip"))
        val plainVaultFile = File(context.filesDir, "vault/notes/plain.enc").apply {
            parentFile?.mkdirs()
            writeText("PLAINTEXT_BACKUP_PAYLOAD")
        }

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val plainBackup = File(workDir, "plaintext_backup.zip")
        val exportPlainDone = CompletableDeferred<Result<Unit>>()
        viewModel.exportBackup("", plainBackup) { exportPlainDone.complete(it) }
        assertTrue(exportPlainDone.await().isSuccess)

        // Legacy 10,000-iteration encrypted copy of the exported plaintext ZIP
        val salt = ByteArray(16).apply { SecureRandom().nextBytes(this) }
        val iv = ByteArray(12).apply { SecureRandom().nextBytes(this) }
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec("LegacyIter!1".toCharArray(), salt, 10_000, 256)
        val key = SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val legacyEncryptedBytes = ByteArrayOutputStream().apply {
            write(salt)
            write(iv)
            write(cipher.doFinal(plainBackup.readBytes()))
        }.toByteArray()
        val legacyBackup = File(workDir, "legacy_10k.zip").apply { writeBytes(legacyEncryptedBytes) }

        // Mutate live state, then verify tampered ciphertext rejects BEFORE closing Room or touching live sentinel
        db.vaultDao().deleteItemById("plain-item")
        db.vaultDao().insertOrUpdateItem(sampleEntity("live-sentinel", "Must Survive Tamper"))
        plainVaultFile.writeText("LIVE_SENTINEL_UNTOUCHED")

        val tamperedBytes = legacyEncryptedBytes.copyOf()
        tamperedBytes[tamperedBytes.size - 1] = (tamperedBytes[tamperedBytes.size - 1].toInt() xor 0xFF).toByte()
        val tamperedBackup = File(workDir, "tampered.zip").apply { writeBytes(tamperedBytes) }

        val tamperDone = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("LegacyIter!1", tamperedBackup) { tamperDone.complete(it) }
        val tamperRes = tamperDone.await()
        assertTrue(tamperRes.isFailure)
        assertTrue(tamperRes.exceptionOrNull() is BackupRestoreError.DecryptionFailed)
        assertTrue("Room DB must remain open after AEAD failure", db.isOpen)
        assertEquals("LIVE_SENTINEL_UNTOUCHED", plainVaultFile.readText())
        assertEquals(listOf("live-sentinel"), db.vaultDao().getAllItemsSync().map { it.id })

        // Now restore the valid legacy 10,000-iteration backup cleanly
        val legacyDone = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("LegacyIter!1", legacyBackup) { legacyDone.complete(it) }
        assertTrue("Legacy 10k iteration restore should succeed", legacyDone.await().isSuccess)
        assertEquals(listOf("plain-item"), VaultDatabase.getInstance(context).vaultDao().getAllItemsSync().map { it.id })
        assertEquals("PLAINTEXT_BACKUP_PAYLOAD", plainVaultFile.readText())

        // Mutate and restore the plaintext backup cleanly
        plainVaultFile.writeText("OVERWRITE_ME")
        val plainImportDone = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("", plainBackup) { plainImportDone.complete(it) }
        assertTrue(plainImportDone.await().isSuccess)
        assertEquals("PLAINTEXT_BACKUP_PAYLOAD", plainVaultFile.readText())
        assertNoTempRemnants()
    }

    @Test
    fun `conservative memory and available storage checks fail safely without modifying live state`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("sentinel-id", "Sentinel"))
        val sentinelFile = File(context.filesDir, "vault/temp/sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("SENTINEL_OK")
        }

        // Build an incompressible synthetic 6 MiB encrypted archive (cannot compress away)
        val rawPayload = File(workDir, "six_mib_raw.bin")
        writeIncompressiblePseudoRandomFile(rawPayload, 6L * 1024L * 1024L, seed = 909L)
        val payloadZip = File(workDir, "six_mib_plain.zip")
        ZipOutputStream(payloadZip.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("vault/temp/big.enc"))
            rawPayload.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
        val salt = ByteArray(16).apply { SecureRandom().nextBytes(this) }
        val iv = ByteArray(12).apply { SecureRandom().nextBytes(this) }
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val key = SecretKeySpec(factory.generateSecret(PBEKeySpec("MemCheck!1".toCharArray(), salt, 100_000, 256)).encoded, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val encryptedSixMib = File(workDir, "six_mib_enc.zip").apply {
            writeBytes(ByteArrayOutputStream().apply {
                write(salt)
                write(iv)
                write(cipher.doFinal(payloadZip.readBytes()))
            }.toByteArray())
        }

        // 1. Constrained heap (10 MiB available -> 4.5 MiB legacy AEAD ceiling) rejects 6 MiB encrypted file safely
        val lowHeapManager = BackupRestoreManager(
            context = context,
            availableHeapProvider = { 10L * 1024L * 1024L }
        )
        val lowHeapVm = SettingsViewModel(
            context = context,
            securityPreferences = SecurityPreferences(context),
            backupRestoreManager = lowHeapManager
        )
        val heapRes = lowHeapVm.runImportBackup("MemCheck!1", encryptedSixMib)
        assertTrue(heapRes.isFailure)
        assertTrue(heapRes.exceptionOrNull() is BackupRestoreError.ArchiveBoundsExceeded)
        assertTrue(db.isOpen)
        assertEquals("SENTINEL_OK", sentinelFile.readText())

        // 2. Constrained disk space rejects both export and restore with InsufficientStorage
        val lowDiskManager = BackupRestoreManager(
            context = context,
            storageHeadroomBytes = 1024L,
            availableStorageProvider = { 512L }
        )
        val lowDiskVm = SettingsViewModel(
            context = context,
            securityPreferences = SecurityPreferences(context),
            backupRestoreManager = lowDiskManager
        )
        val exportLowDisk = lowDiskVm.runExportBackup("", File(workDir, "wont_write.zip"))
        assertTrue(exportLowDisk.exceptionOrNull() is BackupRestoreError.InsufficientStorage)

        val importLowDisk = lowDiskVm.runImportBackup("", payloadZip)
        assertTrue(importLowDisk.exceptionOrNull() is BackupRestoreError.InsufficientStorage)
        assertTrue(db.isOpen)
        assertEquals("SENTINEL_OK", sentinelFile.readText())
        assertNoTempRemnants()
    }

    @Test
    fun `mid commit IO failure and post commit verification failure roll back live database and vault files completely`() = runBlocking {
        // Export a valid backup containing "backup-item" + "vault/images/backup_img.enc"
        val exportDb = VaultDatabase.getInstance(context)
        exportDb.vaultDao().insertOrUpdateItem(sampleEntity("backup-item", "Backup Item"))
        val backupVaultFile = File(context.filesDir, "vault/images/backup_img.enc").apply {
            parentFile?.mkdirs()
            writeText("BACKUP_FILE_CONTENT")
        }

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val validBackup = File(workDir, "rollback_source_backup.zip")
        assertTrue(viewModel.runExportBackup("RollbackPass!7", validBackup).isSuccess)

        // Replace live state with distinct pre-restore DB record and vault file
        exportDb.vaultDao().deleteItemById("backup-item")
        exportDb.vaultDao().insertOrUpdateItem(sampleEntity("live-pre-restore", "Live Pre Restore"))
        backupVaultFile.delete()
        val liveOnlyFile = File(context.filesDir, "vault/temp/live_only.enc").apply {
            parentFile?.mkdirs()
            writeText("LIVE_PRE_RESTORE_BYTES")
        }

        // 1. Mid-commit IO failure after database file is written but when writing vault target
        val midCommitFail = viewModel.runImportBackup(
            password = "RollbackPass!7",
            backupFile = validBackup,
            beforeTargetWriteHook = { target ->
                if (target.name == "backup_img.enc") {
                    throw IOException("Simulated disk write failure mid-commit")
                }
            }
        )
        assertTrue(midCommitFail.isFailure)
        assertTrue(midCommitFail.exceptionOrNull() is BackupRestoreError.CommitFailed)

        val dbAfterCommitFail = VaultDatabase.getInstance(context)
        assertTrue(dbAfterCommitFail.isOpen)
        assertEquals(listOf("live-pre-restore"), dbAfterCommitFail.vaultDao().getAllItemsSync().map { it.id })
        assertEquals("LIVE_PRE_RESTORE_BYTES", liveOnlyFile.readText())
        assertFalse(backupVaultFile.exists())
        assertNoTempRemnants()

        // 2. Post-commit Room verification failure triggers full DB & vault rollback
        val verifyFail = viewModel.runImportBackup(
            password = "RollbackPass!7",
            backupFile = validBackup,
            postRestoreVerifyHook = {
                throw IllegalStateException("Simulated post-restore verification failure")
            }
        )
        assertTrue(verifyFail.isFailure)
        assertTrue(verifyFail.exceptionOrNull() is BackupRestoreError.CommitFailed)

        val dbAfterVerifyFail = VaultDatabase.getInstance(context)
        assertTrue(dbAfterVerifyFail.isOpen)
        assertEquals(listOf("live-pre-restore"), dbAfterVerifyFail.vaultDao().getAllItemsSync().map { it.id })
        assertEquals("LIVE_PRE_RESTORE_BYTES", liveOnlyFile.readText())
        assertFalse(backupVaultFile.exists())
        assertNoTempRemnants()
    }

    @Test
    fun `restore coordinates with StorageServiceImpl and clears stale coordinator lifecycle cache`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("base-item", "Base Item"))
        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val backupFile = File(workDir, "coord_backup.zip")
        assertTrue(viewModel.runExportBackup("", backupFile).isSuccess)

        val storageService = StorageServiceImpl(context)
        assertTrue(storageService.writeEncryptedPayload("stale-item", "STALE".toByteArray()).isSuccess)
        assertTrue(storageService.updateLifecycleState("stale-item", VaultFileLifecycleState.AVAILABLE).isSuccess)
        assertTrue(storageService.exists("stale-item"))

        val importRes = viewModel.runImportBackup("", backupFile)
        assertTrue("Expected importBackup success but failed: ${importRes.exceptionOrNull()?.stackTraceToString()}", importRes.isSuccess)

        assertFalse("Stale item file should be removed by restore", storageService.exists("stale-item"))
        assertEquals(
            "Coordinator lifecycle cache should be reset after restore",
            VaultFileLifecycleState.CREATED,
            storageService.getLifecycleState("stale-item")
        )
    }
}

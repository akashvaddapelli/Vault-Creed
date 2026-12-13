package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.storage.db.VaultDatabase
import com.example.ui.settings.BackupRestoreError
import com.example.ui.settings.BackupRestoreManager
import com.example.ui.settings.SettingsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.nio.file.Files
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
class BackupRestoreValidationTest {

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var syntheticLiveDbDir: File
    private lateinit var syntheticLiveVaultDir: File
    private lateinit var manager: BackupRestoreManager

    private fun buildZipFile(name: String, entries: List<Pair<String, ByteArray?>>): File {
        val outFile = File(workDir, name)
        outFile.parentFile?.mkdirs()
        ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
            for ((entryName, payload) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                if (!entryName.endsWith("/") && payload != null) {
                    zos.write(payload)
                }
                zos.closeEntry()
            }
        }
        return outFile
    }

    private fun encryptSyntheticBackup(zipBytes: ByteArray, password: String, iterations: Int = 100000): ByteArray {
        val salt = ByteArray(16).apply { SecureRandom().nextBytes(this) }
        val iv = ByteArray(12).apply { SecureRandom().nextBytes(this) }
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val secretKey = SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(zipBytes)
        return ByteArrayOutputStream().apply {
            write(salt)
            write(iv)
            write(ciphertext)
        }.toByteArray()
    }

    private fun assertNoStagingRemnants() {
        val protectedRestoreStaging = BackupRestoreManager.resolveRestoreStagingParent(context)
        val protectedLeftover = protectedRestoreStaging.listFiles()?.toList().orEmpty()
        assertTrue("Expected empty protected staging directory, found: $protectedLeftover", protectedLeftover.isEmpty())

        val stagingParent = File(context.cacheDir, "restore_staging")
        val leftover = stagingParent.listFiles()?.toList().orEmpty()
        assertTrue("Expected empty cache staging directory, found: $leftover", leftover.isEmpty())
    }

    private fun resetVaultDatabaseSingleton() {
        val field = VaultDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val existing = field.get(null) as? VaultDatabase
        if (existing != null && existing.isOpen) {
            existing.close()
        }
        field.set(null, null)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetVaultDatabaseSingleton()
        context = ApplicationProvider.getApplicationContext()
        workDir = File(context.cacheDir, "b3_test_work_${System.nanoTime()}").apply { mkdirs() }
        syntheticLiveDbDir = File(workDir, "synthetic_live_db").apply { mkdirs() }
        syntheticLiveVaultDir = File(workDir, "synthetic_live_vault").apply { mkdirs() }
        File(context.cacheDir, "restore_staging").deleteRecursively()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        manager = BackupRestoreManager(context)
    }

    @After
    fun tearDown() {
        resetVaultDatabaseSingleton()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        workDir.deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun `valid unencrypted and encrypted backups with nested vault files stage and commit to synthetic target cleanly`() {
        val dbBytes = "synthetic-sqlite-header".toByteArray()
        val walBytes = "synthetic-wal".toByteArray()
        val topEncBytes = "synthetic-encrypted-item".toByteArray()
        val nestedEncBytes = "synthetic-nested-vault-item".toByteArray()

        val plainZip = buildZipFile(
            "valid_plain.zip",
            listOf(
                "databases/" to null,
                "databases/vault_metadata.db" to dbBytes,
                "databases/vault_metadata.db-wal" to walBytes,
                "vault/" to null,
                "vault/temp/" to null,
                "vault/temp/item1.enc" to topEncBytes,
                "vault/images/nested/album/item2.enc" to nestedEncBytes
            )
        )

        // 1. Unencrypted staging & commit into isolated synthetic directories
        val stagedPlain = manager.prepareStagedRestore(
            backupFile = plainZip,
            password = "",
            liveDbDir = syntheticLiveDbDir,
            liveVaultRoot = syntheticLiveVaultDir
        ).getOrThrow()

        assertEquals(4, stagedPlain.fileCount)
        assertTrue(stagedPlain.stagingRoot.exists())
        assertTrue(stagedPlain.commitToLive(syntheticLiveDbDir, syntheticLiveVaultDir).isSuccess)
        stagedPlain.cleanup()

        assertArrayEquals(dbBytes, File(syntheticLiveDbDir, "vault_metadata.db").readBytes())
        assertArrayEquals(walBytes, File(syntheticLiveDbDir, "vault_metadata.db-wal").readBytes())
        assertArrayEquals(topEncBytes, File(syntheticLiveVaultDir, "temp/item1.enc").readBytes())
        assertArrayEquals(nestedEncBytes, File(syntheticLiveVaultDir, "images/nested/album/item2.enc").readBytes())
        assertNoStagingRemnants()

        // 2. Encrypted round-trip into clean isolated synthetic directories
        val encryptedTargetDb = File(workDir, "enc_live_db").apply { mkdirs() }
        val encryptedTargetVault = File(workDir, "enc_live_vault").apply { mkdirs() }
        val encryptedFile = File(workDir, "valid_encrypted.zip").apply {
            writeBytes(encryptSyntheticBackup(plainZip.readBytes(), "SyntheticPass!42"))
        }

        val stagedEncrypted = manager.prepareStagedRestore(
            backupFile = encryptedFile,
            password = "SyntheticPass!42",
            liveDbDir = encryptedTargetDb,
            liveVaultRoot = encryptedTargetVault
        ).getOrThrow()
        assertTrue(stagedEncrypted.commitToLive(encryptedTargetDb, encryptedTargetVault).isSuccess)
        stagedEncrypted.cleanup()

        assertArrayEquals(nestedEncBytes, File(encryptedTargetVault, "images/nested/album/item2.enc").readBytes())
        assertNoStagingRemnants()
    }

    @Test
    fun `policy invalid destination categories and unsafe path segments are rejected without touching sentinel`() {
        val sentinelDb = File(syntheticLiveDbDir, "vault_metadata.db").apply {
            writeText("SYNTHETIC_DB_SENTINEL")
        }
        val sentinelVault = File(syntheticLiveVaultDir, "temp/sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("SYNTHETIC_VAULT_SENTINEL")
        }

        val invalidEntries = listOf(
            "preferences/theme.xml" to "disallowed-category",
            "vault_metadata.db" to "root-level-file",
            "databases/unlisted_other.db" to "disallowed-db-name",
            "databases/nested/vault_metadata.db" to "nested-db-dir",
            "/vault/temp/abs.enc" to "leading-slash",
            "vault\\temp\\slash.enc" to "backslash",
            "C:/vault/temp/drive.enc" to "drive-prefix",
            "vault/sub/../temp/normalized.enc" to "dot-dot-segment",
            "vault/./temp/dot.enc" to "dot-segment",
            "vault//temp/empty.enc" to "empty-segment"
        )

        invalidEntries.forEachIndexed { idx, (badEntryName, label) ->
            val archive = buildZipFile(
                "invalid_policy_$idx.zip",
                listOf(
                    "vault/temp/valid_first.enc" to "should-not-commit".toByteArray(),
                    badEntryName to label.toByteArray()
                )
            )

            val result = manager.prepareStagedRestore(
                backupFile = archive,
                password = "",
                liveDbDir = syntheticLiveDbDir,
                liveVaultRoot = syntheticLiveVaultDir
            )

            assertTrue("Expected failure for $badEntryName", result.isFailure)
            assertTrue(
                "Expected UnsafeArchivePath for $badEntryName but got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is BackupRestoreError.UnsafeArchivePath
            )
            assertEquals("SYNTHETIC_DB_SENTINEL", sentinelDb.readText())
            assertEquals("SYNTHETIC_VAULT_SENTINEL", sentinelVault.readText())
            assertFalse(File(syntheticLiveVaultDir, "temp/valid_first.enc").exists())
            assertNoStagingRemnants()
        }
    }

    @Test
    fun `malformed archives collisions bounds and wrong password fail cleanly and preserve sentinel`() {
        val sentinelVault = File(syntheticLiveVaultDir, "temp/sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("SYNTHETIC_VAULT_SENTINEL")
        }

        // 1. Non-ZIP content
        val nonZip = File(workDir, "not_a_zip.zip").apply { writeText("plain-non-zip-content") }
        val nonZipRes = manager.prepareStagedRestore(nonZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(nonZipRes.exceptionOrNull() is BackupRestoreError.InvalidArchiveFormat)

        // 2. Empty 0-entry ZIP
        val emptyZip = buildZipFile("empty.zip", emptyList())
        val emptyRes = manager.prepareStagedRestore(emptyZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(emptyRes.exceptionOrNull() is BackupRestoreError.InvalidArchiveFormat)

        // 3. Truncated ZIP (valid magic, broken central directory)
        val validZip = buildZipFile("valid_source.zip", listOf("vault/temp/a.enc" to "payload".toByteArray()))
        val truncatedZip = File(workDir, "truncated.zip").apply {
            val all = validZip.readBytes()
            writeBytes(all.copyOf(all.size / 2))
        }
        val truncRes = manager.prepareStagedRestore(truncatedZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(truncRes.exceptionOrNull() is BackupRestoreError.InvalidArchiveFormat)

        // 4. Wrong password on encrypted backup
        val encryptedZip = File(workDir, "encrypted.zip").apply {
            writeBytes(encryptSyntheticBackup(validZip.readBytes(), "CorrectPassword"))
        }
        val wrongPassRes = manager.prepareStagedRestore(encryptedZip, "WrongPassword", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(wrongPassRes.exceptionOrNull() is BackupRestoreError.DecryptionFailed)

        // 5. Duplicate & file-vs-directory conflicts
        val duplicateZip = buildZipFile(
            "duplicate.zip",
            listOf(
                "vault/temp/Item.enc" to "first".toByteArray(),
                "vault/temp/item.enc" to "second".toByteArray()
            )
        )
        val dupRes = manager.prepareStagedRestore(duplicateZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(dupRes.exceptionOrNull() is BackupRestoreError.ArchiveCollision)

        val fileVsDirZip = buildZipFile(
            "file_vs_dir.zip",
            listOf(
                "vault/folder" to "file-payload".toByteArray(),
                "vault/folder/nested.enc" to "nested-payload".toByteArray()
            )
        )
        val fvdRes = manager.prepareStagedRestore(fileVsDirZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(fvdRes.exceptionOrNull() is BackupRestoreError.ArchiveCollision)

        // 6. Entry bounds enforcement
        val boundedManager = BackupRestoreManager(
            context = context,
            maxBackupFileBytes = 1024L * 1024L,
            maxEntryCount = 10,
            maxEntryUncompressedBytes = 32L,
            maxTotalUncompressedBytes = 64L
        )
        val oversizedEntryZip = buildZipFile(
            "oversized.zip",
            listOf("vault/temp/large.enc" to ByteArray(64) { 0x41 })
        )
        val boundsRes = boundedManager.prepareStagedRestore(oversizedEntryZip, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue(boundsRes.exceptionOrNull() is BackupRestoreError.ArchiveBoundsExceeded)

        assertEquals("SYNTHETIC_VAULT_SENTINEL", sentinelVault.readText())
        assertNoStagingRemnants()
    }

    @Test
    fun `symlinked live destination subdirectory is rejected prior to any live mutation`() {
        val outsideDir = File(workDir, "outside_dir").apply { mkdirs() }
        val symlinkSubdir = File(syntheticLiveVaultDir, "linked_sub")
        Files.createSymbolicLink(symlinkSubdir.toPath(), outsideDir.toPath())

        val archive = buildZipFile(
            "target_symlink.zip",
            listOf("vault/linked_sub/item.enc" to "data".toByteArray())
        )
        val res = manager.prepareStagedRestore(archive, "", syntheticLiveDbDir, syntheticLiveVaultDir)
        assertTrue("Symlinked destination must fail", res.isFailure)
        assertTrue(res.exceptionOrNull() is BackupRestoreError.UnsafeArchivePath)
        assertFalse(File(outsideDir, "item.enc").exists())
        assertNoStagingRemnants()
    }

    @Test
    fun `SettingsViewModel exportBackup output validates and stages cleanly into synthetic target directories`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.openHelper.writableDatabase
        val syntheticVaultFile = File(context.filesDir, "vault/documents/nested/doc.enc").apply {
            parentFile?.mkdirs()
            writeBytes("synthetic-exported-doc".toByteArray())
        }

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val exportedZip = File(workDir, "exported_roundtrip.zip")
        val exportDone = CompletableDeferred<Result<Unit>>()
        viewModel.exportBackup("RoundTripPass!99", exportedZip) { exportDone.complete(it) }
        assertTrue("exportBackup should succeed", exportDone.await().isSuccess)
        assertTrue(exportedZip.exists())

        val targetDb = File(workDir, "roundtrip_target_db").apply { mkdirs() }
        val targetVault = File(workDir, "roundtrip_target_vault").apply { mkdirs() }
        val staged = manager.prepareStagedRestore(
            backupFile = exportedZip,
            password = "RoundTripPass!99",
            liveDbDir = targetDb,
            liveVaultRoot = targetVault
        ).getOrThrow()
        assertTrue(staged.stagedRelativePaths().contains("vault/documents/nested/doc.enc"))
        assertTrue(staged.stagedRelativePaths().contains("databases/vault_metadata.db"))
        assertTrue(staged.commitToLive(targetDb, targetVault).isSuccess)
        staged.cleanup()

        assertArrayEquals(
            syntheticVaultFile.readBytes(),
            File(targetVault, "documents/nested/doc.enc").readBytes()
        )
        assertTrue(File(targetDb, "vault_metadata.db").exists())
        assertNoStagingRemnants()
    }

    @Test
    fun `SettingsViewModel importBackup rejects invalid archive before closing Room or modifying live sentinel`() = runBlocking {
        val liveVaultSentinel = File(context.filesDir, "vault/temp/live_sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("LIVE_VAULT_SENTINEL_INTACT")
        }
        val db = VaultDatabase.getInstance(context)
        db.openHelper.writableDatabase
        assertTrue("VaultDatabase should be open before importBackup", db.isOpen)

        val rejectedBackup = buildZipFile(
            "rejected_archive.zip",
            listOf(
                "vault/temp/staged_only.enc" to "must-never-appear".toByteArray(),
                "disallowed_dir/sample.txt" to "rejected".toByteArray()
            )
        )

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val completion = CompletableDeferred<Result<Unit>>()
        viewModel.importBackup("", rejectedBackup) { completion.complete(it) }
        val result = completion.await()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is BackupRestoreError.UnsafeArchivePath)
        assertTrue("VaultDatabase must remain open when archive validation fails", db.isOpen)
        assertEquals("LIVE_VAULT_SENTINEL_INTACT", liveVaultSentinel.readText())
        assertFalse(File(context.filesDir, "vault/temp/staged_only.enc").exists())
        assertNoStagingRemnants()
    }
}

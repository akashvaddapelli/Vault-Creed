package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.StorageServiceImpl
import com.example.security.SessionManager
import com.example.ui.settings.BackupRestoreError
import com.example.ui.settings.BackupRestoreJournal
import com.example.ui.settings.BackupRestoreManager
import com.example.ui.settings.JournalFileEntry
import com.example.ui.settings.RestoreDestinationCategory
import com.example.ui.settings.RestoreJournalRecord
import com.example.ui.settings.RestoreJournalState
import com.example.ui.settings.RestoreRecoveryManager
import com.example.ui.settings.SettingsViewModel
import com.example.ui.settings.StartupRecoveryBlockedException
import com.example.ui.settings.StartupRecoveryOutcome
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StartupCrashRecoveryTest {

    @get:Rule
    val composeTestRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var liveDbDir: File
    private lateinit var liveVaultRoot: File

    private fun resetVaultDatabaseSingleton() {
        val field = VaultDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val existing = field.get(null) as? VaultDatabase
        if (existing != null && existing.isOpen) {
            existing.close()
        }
        field.set(null, null)
    }

    private fun simulateProcessRestart() {
        resetVaultDatabaseSingleton()
        RestoreRecoveryManager.resetForTesting()
    }

    private fun sampleEntity(id: String, title: String): VaultItemEntity {
        val now = 1_700_000_000_000L
        return VaultItemEntity(
            id = id,
            title = title,
            displayName = "$title.bin",
            category = VaultCategoryType.NOTES.name,
            createdAt = now,
            modifiedAt = now,
            isFavorite = false,
            isPinned = false,
            sizeBytes = 512L,
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "Synthetic Recovery Note",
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

    private fun cleanAllWorkspaces() {
        resetVaultDatabaseSingleton()
        RestoreRecoveryManager.resetForTesting()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        File(context.cacheDir, "backup_export_staging").deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun snapshotLiveStateToStage(
        stageId: String,
        state: RestoreJournalState,
        targetEntries: List<JournalFileEntry> = emptyList()
    ): Pair<File, RestoreJournalRecord> {
        val stageDir = File(BackupRestoreManager.resolveRestoreStagingParent(context), stageId).apply { mkdirs() }
        val rollbackDbDir = File(stageDir, "rollback/databases").apply { mkdirs() }
        val rollbackVaultDir = File(stageDir, "rollback/vault").apply { mkdirs() }

        val rollbackEntries = mutableListOf<JournalFileEntry>()
        var hasMainDb = false
        for (dbName in listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm")) {
            val liveDb = File(liveDbDir, dbName)
            if (liveDb.exists() && liveDb.isFile) {
                if (dbName == "vault_metadata.db") hasMainDb = true
                val copy = File(rollbackDbDir, dbName)
                liveDb.copyTo(copy, overwrite = true)
                val (len, sha) = BackupRestoreJournal.sha256AndLength(copy)
                rollbackEntries.add(JournalFileEntry(RestoreDestinationCategory.DATABASE, dbName, len, sha))
            }
        }

        if (liveVaultRoot.exists()) {
            val rootPath = liveVaultRoot.canonicalPath
            liveVaultRoot.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = file.canonicalPath.substring(rootPath.length).trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                val copy = File(rollbackVaultDir, rel)
                copy.parentFile?.mkdirs()
                file.copyTo(copy, overwrite = true)
                val (len, sha) = BackupRestoreJournal.sha256AndLength(copy)
                rollbackEntries.add(JournalFileEntry(RestoreDestinationCategory.VAULT, rel, len, sha))
            }
        }

        val now = System.currentTimeMillis()
        val record = RestoreJournalRecord(
            version = BackupRestoreJournal.CURRENT_JOURNAL_VERSION,
            operationId = stageId,
            state = state,
            liveDbDirPath = liveDbDir.canonicalPath,
            liveVaultRootPath = liveVaultRoot.canonicalPath,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            rollbackDatabasePresent = hasMainDb,
            rollbackEntries = rollbackEntries,
            targetEntries = targetEntries
        )
        BackupRestoreJournal.writeAtomic(stageDir, record)
        return stageDir to record
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        workDir = File(context.cacheDir, "b16_startup_recovery_${System.nanoTime()}").apply { mkdirs() }
        liveDbDir = (context.getDatabasePath("vault_metadata.db").parentFile ?: context.filesDir).apply { mkdirs() }
        liveVaultRoot = File(context.filesDir, "vault")
        cleanAllWorkspaces()
    }

    @After
    fun tearDown() {
        cleanAllWorkspaces()
        workDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `pre-mutation STAGED and ROLLBACK_READY boundaries clean staging and preserve live DB and vault`() = runBlocking {
        // Seed live database and encrypted vault payload
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("pre-mut-1", "Pre-Mutation Keep"))
        VaultDatabase.checkpointIfOpen(context)
        val livePayload = File(liveVaultRoot, "temp/pre_mut_item.enc").apply {
            parentFile?.mkdirs()
            writeText("PRE_MUTATION_VAULT_BYTES")
        }

        // 1. Pre-mutation STAGED journal leftover
        val stagedDir = File(BackupRestoreManager.resolveRestoreStagingParent(context), "stage_${UUID.randomUUID()}").apply {
            mkdirs()
        }
        File(stagedDir, "vault/temp").mkdirs()
        File(stagedDir, "vault/temp/unused_staged.enc").writeText("SHOULD_NEVER_APPLY")
        val stagedNow = System.currentTimeMillis()
        BackupRestoreJournal.writeAtomic(
            stagedDir,
            RestoreJournalRecord(
                operationId = stagedDir.name,
                state = RestoreJournalState.STAGED,
                liveDbDirPath = liveDbDir.canonicalPath,
                liveVaultRootPath = liveVaultRoot.canonicalPath,
                createdAtEpochMs = stagedNow,
                updatedAtEpochMs = stagedNow,
                rollbackDatabasePresent = false,
                rollbackEntries = emptyList(),
                targetEntries = emptyList()
            )
        )

        simulateProcessRestart()
        val dbAfterStaged = VaultDatabase.getInstance(context)
        assertEquals(listOf("pre-mut-1"), dbAfterStaged.vaultDao().getAllItemsSync().map { it.id })
        assertEquals("PRE_MUTATION_VAULT_BYTES", livePayload.readText())
        assertFalse("STAGED leftover must be cleaned on startup", stagedDir.exists())

        // 2. Pre-mutation ROLLBACK_READY journal leftover
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()
        val (readyDir, _) = snapshotLiveStateToStage(
            stageId = "stage_${UUID.randomUUID()}",
            state = RestoreJournalState.ROLLBACK_READY
        )
        assertTrue(readyDir.exists())

        simulateProcessRestart()
        val storage = StorageServiceImpl(context)
        assertTrue(storage.exists("pre_mut_item"))
        assertArrayEquals(
            "PRE_MUTATION_VAULT_BYTES".toByteArray(),
            storage.readEncryptedPayload("pre_mut_item").getOrThrow()
        )
        assertEquals(
            listOf("pre-mut-1"),
            VaultDatabase.getInstance(context).vaultDao().getAllItemsSync().map { it.id }
        )
        assertFalse("ROLLBACK_READY leftover must be cleaned on startup", readyDir.exists())
    }

    @Test
    fun `partial commit in COMMITTING reconciles rollback, purges stale WAL SHM, and unlocks first Room access`() = runBlocking {
        // Seed pre-restore state (2 items + nested vault files), checkpoint & close
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("orig-item-1", "Original Row 1"))
        db.vaultDao().insertOrUpdateItem(sampleEntity("orig-item-2", "Original Row 2"))
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()

        val origVaultNote = File(liveVaultRoot, "notes/orig_note.enc").apply {
            parentFile?.mkdirs()
            writeText("ORIGINAL_NOTE_PAYLOAD")
        }
        val origNestedDoc = File(liveVaultRoot, "documents/2026/tax.enc").apply {
            parentFile?.mkdirs()
            writeText("ORIGINAL_NESTED_TAX")
        }

        // Snapshot complete pre-restore state with COMMITTING journal
        val (stageDir, _) = snapshotLiveStateToStage(
            stageId = "stage_${UUID.randomUUID()}",
            state = RestoreJournalState.COMMITTING
        )
        // Simulate crash mid-commit: corrupt/overwrite main DB, inject mismatched stale WAL/SHM,
        // delete nested file, overwrite note, and leave partial stray file.
        File(liveDbDir, "vault_metadata.db").writeBytes("CORRUPT_PARTIAL_DB_HEADER".toByteArray())
        File(liveDbDir, "vault_metadata.db-wal").writeBytes("STALE_ORPHANED_WAL_FRAME".toByteArray())
        File(liveDbDir, "vault_metadata.db-shm").writeBytes("STALE_ORPHANED_SHM_INDEX".toByteArray())
        origNestedDoc.delete()
        origVaultNote.writeText("PARTIAL_NEW_NOTE")
        val strayPartial = File(liveVaultRoot, "temp/partial_target.enc").apply {
            parentFile?.mkdirs()
            writeText("PARTIAL_TARGET")
        }

        // Cold startup via first normal Room access
        simulateProcessRestart()
        val recoveredDb = VaultDatabase.getInstance(context)
        assertEquals(
            listOf("orig-item-1", "orig-item-2"),
            recoveredDb.vaultDao().getAllItemsSync().map { it.id }.sorted()
        )
        assertTrue(recoveredDb.isOpen)
        assertEquals("ORIGINAL_NOTE_PAYLOAD", origVaultNote.readText())
        assertEquals("ORIGINAL_NESTED_TAX", origNestedDoc.readText())
        assertFalse("Partial commit target file must be removed", strayPartial.exists())
        assertFalse("Staging dir must be removed after verified rollback", stageDir.exists())

        // Stale orphaned WAL/SHM bytes must never survive or remain paired
        val walFile = File(liveDbDir, "vault_metadata.db-wal")
        if (walFile.exists()) {
            assertFalse(walFile.readBytes().contentEquals("STALE_ORPHANED_WAL_FRAME".toByteArray()))
        }
        val quickCheckOk = recoveredDb.openHelper.writableDatabase.query("PRAGMA quick_check").use { c ->
            c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
        }
        assertTrue("PRAGMA quick_check must pass after startup reconciliation", quickCheckOk)
    }

    @Test
    fun `interrupted recovery in RECOVERING state reconciles idempotently across retries`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("recover-retry-1", "Retry Row"))
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()

        val vaultFile = File(liveVaultRoot, "temp/retry_payload.enc").apply {
            parentFile?.mkdirs()
            writeText("RETRY_ORIGINAL_BYTES")
        }

        // Persist RECOVERING journal (simulating crash mid-previous recovery attempt)
        val (stageDir, _) = snapshotLiveStateToStage(
            stageId = "stage_${UUID.randomUUID()}",
            state = RestoreJournalState.RECOVERING
        )

        // Simulate partially overwritten live DB + missing vault file + stale WAL during interrupted recovery
        File(liveDbDir, "vault_metadata.db").writeBytes("HALF_RECOVERED_BYTES".toByteArray())
        File(liveDbDir, "vault_metadata.db-wal").writeBytes("OLD_STALE_WAL".toByteArray())
        vaultFile.delete()

        simulateProcessRestart()
        // First startup triggers StorageServiceImpl BEFORE Room
        val storageService = StorageServiceImpl(context)
        assertTrue(storageService.exists("retry_payload"))
        assertArrayEquals("RETRY_ORIGINAL_BYTES".toByteArray(), storageService.readEncryptedPayload("retry_payload").getOrThrow())
        assertFalse("RECOVERING stage dir must be cleaned once reconciliation succeeds", stageDir.exists())

        // Subsequent normal calls and repeated startup checks are idempotent and see recovered Room DB
        val secondOutcome = RestoreRecoveryManager.reconcileOnStartup(context).getOrThrow()
        assertEquals(StartupRecoveryOutcome.Clean, secondOutcome)
        val reopenedDb = VaultDatabase.getInstance(context)
        assertEquals(listOf("recover-retry-1"), reopenedDb.vaultDao().getAllItemsSync().map { it.id })
    }

    @Test
    fun `verified VERIFIED and ROLLED_BACK leftovers clean staging without reverting live state`() = runBlocking {
        // Seed current verified live state
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("current-verified", "Current Verified Row"))
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()

        val currentFile = File(liveVaultRoot, "notes/current_live.enc").apply {
            parentFile?.mkdirs()
            writeText("CURRENT_LIVE_BYTES")
        }

        // Write VERIFIED journal whose rollback snapshot contains different old data that must NOT be restored
        val verifiedStage = File(BackupRestoreManager.resolveRestoreStagingParent(context), "stage_${UUID.randomUUID()}").apply {
            mkdirs()
        }
        File(verifiedStage, "rollback/vault/notes").mkdirs()
        File(verifiedStage, "rollback/vault/notes/old_pre_verify.enc").writeText("OLD_DATA_DO_NOT_RESTORE")
        val now = System.currentTimeMillis()
        BackupRestoreJournal.writeAtomic(
            verifiedStage,
            RestoreJournalRecord(
                operationId = verifiedStage.name,
                state = RestoreJournalState.VERIFIED,
                liveDbDirPath = liveDbDir.canonicalPath,
                liveVaultRootPath = liveVaultRoot.canonicalPath,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
                rollbackDatabasePresent = false,
                rollbackEntries = emptyList(),
                targetEntries = emptyList()
            )
        )

        simulateProcessRestart()
        val dbAfterVerified = VaultDatabase.getInstance(context)
        assertEquals(listOf("current-verified"), dbAfterVerified.vaultDao().getAllItemsSync().map { it.id })
        assertEquals("CURRENT_LIVE_BYTES", currentFile.readText())
        assertFalse(File(liveVaultRoot, "notes/old_pre_verify.enc").exists())
        assertFalse(verifiedStage.exists())

        // Same for ROLLED_BACK leftover
        val rolledBackStage = File(BackupRestoreManager.resolveRestoreStagingParent(context), "stage_${UUID.randomUUID()}").apply {
            mkdirs()
        }
        BackupRestoreJournal.writeAtomic(
            rolledBackStage,
            RestoreJournalRecord(
                operationId = rolledBackStage.name,
                state = RestoreJournalState.ROLLED_BACK,
                liveDbDirPath = liveDbDir.canonicalPath,
                liveVaultRootPath = liveVaultRoot.canonicalPath,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
                rollbackDatabasePresent = false,
                rollbackEntries = emptyList(),
                targetEntries = emptyList()
            )
        )

        simulateProcessRestart()
        assertEquals(listOf("current-verified"), VaultDatabase.getInstance(context).vaultDao().getAllItemsSync().map { it.id })
        assertFalse(rolledBackStage.exists())
    }

    @Test
    fun `invalid missing ambiguous evidence and legacy artifacts fail closed preserving evidence and blocking Room and vault`() = runBlocking {
        // Create baseline live sentinel that must NEVER be overwritten when failing closed
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("fail-closed-sentinel", "Sentinel"))
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()
        val sentinelVault = File(liveVaultRoot, "temp/fail_closed_sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("FAIL_CLOSED_SENTINEL_UNTOUCHED")
        }

        fun assertFailsClosedAndPreserves(evidenceCheck: () -> Boolean, setupArtifact: () -> Unit) {
            simulateProcessRestart()
            BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
            File(context.cacheDir, "restore_staging").deleteRecursively()
            setupArtifact()

            try {
                VaultDatabase.getInstance(context)
                fail("Expected VaultDatabase.getInstance to fail closed")
            } catch (_: StartupRecoveryBlockedException) {
                // Expected fail closed
            }

            // Repeated access stays latched/blocked and StorageServiceImpl is also blocked
            try {
                runBlocking {
                    StorageServiceImpl(context).exists("fail_closed_sentinel")
                }
                fail("Expected StorageServiceImpl to fail closed")
            } catch (_: StartupRecoveryBlockedException) {
                // Expected fail closed
            }

            assertTrue("Evidence must remain preserved on disk on fail-closed", evidenceCheck())
            assertEquals("FAIL_CLOSED_SENTINEL_UNTOUCHED", sentinelVault.readText())
        }

        val protectedParent = BackupRestoreManager.resolveRestoreStagingParent(context)

        // 1. Legacy retained stage_*/rollback without journal
        val legacyDir = File(protectedParent, "stage_legacy_no_journal")
        val legacyFile = File(legacyDir, "rollback/vault/temp/old.enc")
        assertFailsClosedAndPreserves({ legacyFile.exists() }) {
            legacyFile.parentFile?.mkdirs()
            legacyFile.writeText("LEGACY_EVIDENCE")
        }

        // 2. Legacy cacheDir/restore_staging artifact
        val legacyCacheFile = File(context.cacheDir, "restore_staging/stage_old/rollback/marker.txt")
        assertFailsClosedAndPreserves({ legacyCacheFile.exists() }) {
            legacyCacheFile.parentFile?.mkdirs()
            legacyCacheFile.writeText("CACHE_LEGACY")
        }

        // 3. Corrupt / tampered journal SHA-256
        val tamperedStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val tamperedJournal = File(tamperedStage, BackupRestoreJournal.JOURNAL_FILE_NAME)
        assertFailsClosedAndPreserves({ tamperedJournal.exists() }) {
            snapshotLiveStateToStage(tamperedStage.name, RestoreJournalState.COMMITTING)
            val mutated = tamperedJournal.readText().replace("COMMITTING", "VERIFIED")
            tamperedJournal.writeText(mutated)
        }

        // 4. Unknown journal schema version
        val badVersionStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val badVersionJournal = File(badVersionStage, BackupRestoreJournal.JOURNAL_FILE_NAME)
        assertFailsClosedAndPreserves({ badVersionJournal.exists() }) {
            badVersionStage.mkdirs()
            badVersionJournal.writeText("""{"version": 99, "operationId": "${badVersionStage.name}", "state": "COMMITTING"}""")
        }

        // 5. Unknown journal state
        val badStateStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val badStateJournal = File(badStateStage, BackupRestoreJournal.JOURNAL_FILE_NAME)
        assertFailsClosedAndPreserves({ badStateJournal.exists() }) {
            badStateStage.mkdirs()
            badStateJournal.writeText("""{"version": 1, "operationId": "${badStateStage.name}", "state": "MYSTERY_STATE"}""")
        }

        // 6. Missing rollback file listed in COMMITTING manifest
        val missingSnapStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val missingSnapJournal = File(missingSnapStage, BackupRestoreJournal.JOURNAL_FILE_NAME)
        assertFailsClosedAndPreserves({ missingSnapJournal.exists() }) {
            snapshotLiveStateToStage(missingSnapStage.name, RestoreJournalState.COMMITTING)
            File(missingSnapStage, "rollback/vault/temp/fail_closed_sentinel.enc").delete()
        }

        // 7. SHA-256 mismatch on rollback snapshot file
        val badHashStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val badHashFile = File(badHashStage, "rollback/vault/temp/fail_closed_sentinel.enc")
        assertFailsClosedAndPreserves({ badHashFile.exists() }) {
            snapshotLiveStateToStage(badHashStage.name, RestoreJournalState.COMMITTING)
            badHashFile.writeText("TAMPERED_SNAPSHOT_BYTES____")
        }

        // 8. Ambiguous multiple non-terminal journals
        val multi1 = File(protectedParent, "stage_${UUID.randomUUID()}")
        val multi2 = File(protectedParent, "stage_${UUID.randomUUID()}")
        assertFailsClosedAndPreserves({ multi1.exists() && multi2.exists() }) {
            snapshotLiveStateToStage(multi1.name, RestoreJournalState.COMMITTING)
            snapshotLiveStateToStage(multi2.name, RestoreJournalState.ROLLBACK_READY)
        }

        // 9. Symlink in rollback directory
        val symStage = File(protectedParent, "stage_${UUID.randomUUID()}")
        val outsideTarget = File(workDir, "outside_link.enc").apply { writeText("OUTSIDE") }
        val symLink = File(symStage, "rollback/vault/temp/evil_link.enc")
        assertFailsClosedAndPreserves({ Files.isSymbolicLink(symLink.toPath()) }) {
            snapshotLiveStateToStage(symStage.name, RestoreJournalState.COMMITTING)
            symLink.parentFile?.mkdirs()
            Files.createSymbolicLink(symLink.toPath(), outsideTarget.toPath())
        }
    }

    @Test
    fun `orphaned WAL archive is rejected and failed commit rollback works without recursive gating deadlock`() = runBlocking {
        // Verify archive with WAL only (missing vault_metadata.db) is rejected
        val walOnlyZip = File(workDir, "wal_only.zip")
        ZipOutputStream(walOnlyZip.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("databases/vault_metadata.db-wal"))
            zos.write("ORPHANED_WAL".toByteArray())
            zos.closeEntry()
        }
        val manager = BackupRestoreManager(context)
        val walOnlyRes = manager.prepareStagedRestore(walOnlyZip, "", liveDbDir, liveVaultRoot)
        assertTrue(walOnlyRes.isFailure)
        assertTrue(walOnlyRes.exceptionOrNull() is BackupRestoreError.InvalidArchiveFormat)

        // Verify full production SettingsViewModel restore + verification failure rollback runs cleanly without recursion
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("prod-a", "Prod A"))
        val fileA = File(liveVaultRoot, "notes/prod_a.enc").apply {
            parentFile?.mkdirs()
            writeText("PROD_A_BYTES")
        }
        val vm = SettingsViewModel(context, SecurityPreferences(context), null)
        val backupA = File(workDir, "prod_a.zip")
        assertTrue(vm.runExportBackup("", backupA).isSuccess)

        // Mutate to State B
        db.vaultDao().deleteItemById("prod-a")
        db.vaultDao().insertOrUpdateItem(sampleEntity("prod-b", "Prod B"))
        fileA.writeText("PROD_B_BYTES")

        // Force failure inside postRestoreVerifyHook (tests non-recursive verification + rollback to State B)
        val failRes = vm.runImportBackup(
            password = "",
            backupFile = backupA,
            postRestoreVerifyHook = { throw IllegalStateException("Forced post-verify error") }
        )
        assertTrue(failRes.isFailure)
        assertEquals(listOf("prod-b"), VaultDatabase.getInstance(context).vaultDao().getAllItemsSync().map { it.id })
        assertEquals("PROD_B_BYTES", fileA.readText())
        assertTrue(
            "Staging dir should be empty after clean ROLLED_BACK verification",
            BackupRestoreManager.resolveRestoreStagingParent(context).listFiles()?.toList().orEmpty().isEmpty()
        )
    }

    @Test
    fun `MainActivity blocks launch cleanly when startup recovery fails closed`() {
        val protectedParent = BackupRestoreManager.resolveRestoreStagingParent(context)
        val legacyRollback = File(protectedParent, "stage_corrupt_main/rollback/vault/temp/x.enc")
        legacyRollback.parentFile?.mkdirs()
        legacyRollback.writeText("EVIDENCE_MUST_SURVIVE_ACTIVITY_BLOCK")

        simulateProcessRestart()
        SessionManager.getInstance(context).startApplicationSession()
        SessionManager.getInstance(context).startVaultSession()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(SessionManager.getInstance(context).hasValidApplicationSession())
                assertFalse(SessionManager.getInstance(context).hasValidVaultSession(60))
                assertTrue("Evidence must remain preserved on disk", legacyRollback.exists())
                assertFalse(activity.isFinishing)
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
        }
    }
}

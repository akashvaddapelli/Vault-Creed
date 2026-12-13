package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.SessionManager
import com.example.ui.ai.AiAssistantViewModel
import com.example.ui.audit.AuditCenterViewModel
import com.example.ui.health.StorageHealthDashboardViewModel
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.settings.BackupRestoreError
import com.example.ui.settings.BackupRestoreManager
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupSafetyFollowUpTest {

    @get:Rule
    val composeTestRule = createComposeRule()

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
            category = VaultCategoryType.NOTES.name,
            createdAt = now,
            modifiedAt = now,
            isFavorite = false,
            isPinned = false,
            sizeBytes = 1024L,
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "Synthetic Note",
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

    private fun writeIncompressibleBytes(target: File, totalBytes: Long, seed: Long) {
        target.parentFile?.mkdirs()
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
                remaining -= count
            }
            out.flush()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetVaultDatabaseSingleton()
        context = ApplicationProvider.getApplicationContext()
        workDir = File(context.cacheDir, "b16_followup_${System.nanoTime()}").apply { mkdirs() }
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        File(context.cacheDir, "backup_export_staging").deleteRecursively()
        File(context.cacheDir, "backup_recovery").deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.getExternalFilesDir(null), "backups").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    @After
    fun tearDown() {
        resetVaultDatabaseSingleton()
        BackupRestoreManager.resolveRestoreStagingParent(context).deleteRecursively()
        BackupRestoreManager.resolveExportStagingParent(context).deleteRecursively()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        File(context.cacheDir, "backup_export_staging").deleteRecursively()
        File(context.cacheDir, "backup_recovery").deleteRecursively()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.getExternalFilesDir(null), "backups").deleteRecursively()
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
        workDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun `cache purge coordinates with backup lock and protects staging and recovery artifacts`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("purge-item", "Purge Test Item"))
        val vaultFile = File(context.filesDir, "vault/notes/purge_item.enc").apply {
            parentFile?.mkdirs()
            writeText("SYNTHETIC_VAULT_PAYLOAD")
        }

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val backupFile = File(workDir, "purge_coord_backup.zip")
        assertTrue(viewModel.runExportBackup("", backupFile).isSuccess)

        val genericCacheFile = File(context.cacheDir, "generic_image_preview.tmp").apply {
            writeText("DISPOSABLE_CACHE")
        }
        val protectedRecoveryMarker = File(context.cacheDir, "backup_recovery/rollback_sentinel.bin").apply {
            parentFile?.mkdirs()
            writeText("RECOVERY_SENTINEL")
        }

        val insideCommit = CompletableDeferred<Unit>()
        val allowCommitFinish = CompletableDeferred<Unit>()
        var syncPurgeWhileActive: Result<Unit>? = null

        val restoreJob = launch(Dispatchers.IO) {
            viewModel.runImportBackup(
                password = "",
                backupFile = backupFile,
                beforeTargetWriteHook = { target ->
                    if (target.name == "purge_item.enc") {
                        insideCommit.complete(Unit)
                        runBlocking { allowCommitFinish.await() }
                    }
                }
            )
        }

        insideCommit.await()
        // Synchronous clearCaches() must reject immediately while restore holds coordinator lock
        syncPurgeWhileActive = viewModel.clearCaches()
        assertTrue("Sync cache purge must be rejected during active restore", syncPurgeWhileActive.isFailure)

        // Concurrent suspending cache purge must wait for the coordinator mutex instead of deleting active staging/rollback
        val queuedPurgeStarted = CompletableDeferred<Boolean>()
        val queuedPurgeJob = async(Dispatchers.IO) {
            queuedPurgeStarted.complete(true)
            viewModel.runClearCaches()
        }
        queuedPurgeStarted.await()

        val stagingChildrenDuringRestore = BackupRestoreManager.resolveRestoreStagingParent(context).listFiles()?.toList().orEmpty()
        assertFalse("Staging root must remain intact while restore is mid-commit", stagingChildrenDuringRestore.isEmpty())
        assertTrue("Generic cache file must remain untouched until restore releases lock", genericCacheFile.exists())

        allowCommitFinish.complete(Unit)
        restoreJob.join()
        val queuedPurgeResult = queuedPurgeJob.await()
        assertTrue("Queued cache purge should complete cleanly after restore releases lock", queuedPurgeResult.isSuccess)
        assertFalse("Generic disposable cache file should be purged after lock release", genericCacheFile.exists())
        assertTrue("Protected recovery directory must never be deleted by generic cache purge", protectedRecoveryMarker.exists())
        assertTrue(vaultFile.exists())
    }

    @Test
    fun `failed rollback retains rollback recovery artifacts instead of discarding them in cleanup`() {
        val dbDir = File(workDir, "live_db").apply { mkdirs() }
        val vaultRoot = File(workDir, "live_vault").apply { mkdirs() }
        File(vaultRoot, "notes").mkdirs()
        File(vaultRoot, "notes/original.enc").writeText("ORIGINAL_PRE_RESTORE")

        // Export valid synthetic archive
        val sourceDbDir = File(workDir, "src_db").apply { mkdirs() }
        val sourceVault = File(workDir, "src_vault").apply { mkdirs() }
        File(sourceVault, "notes").mkdirs()
        File(sourceVault, "notes/restored.enc").writeText("NEW_RESTORED_PAYLOAD")
        val archiveFile = File(workDir, "valid_for_rollback_fail.zip")
        java.util.zip.ZipOutputStream(archiveFile.outputStream().buffered()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("vault/notes/restored.enc"))
            zos.write("NEW_RESTORED_PAYLOAD".toByteArray())
            zos.closeEntry()
        }

        val manager = BackupRestoreManager(context)
        val staged = manager.prepareStagedRestore(archiveFile, "", dbDir, vaultRoot).getOrThrow()

        // Make staged commit create rollback snapshot, fail mid-commit, and force rollback() itself to fail
        // by substituting vaultRoot with a regular file inside beforeTargetWriteHook after snapshot was created.
        val commitRes = staged.commitToLive(
            liveDbDir = dbDir,
            liveVaultRoot = vaultRoot,
            beforeTargetWriteHook = { target ->
                if (target.name == "restored.enc") {
                    vaultRoot.deleteRecursively()
                    vaultRoot.writeText("NOT_A_DIRECTORY_BLOCKING_ROLLBACK")
                    throw IOException("Simulated failure forcing rollback failure")
                }
            }
        )

        assertTrue(commitRes.isFailure)
        assertTrue(staged.recoveryArtifactsRetained)
        assertTrue(staged.rollbackRoot.exists())

        staged.cleanup()
        assertTrue("Rollback directory must be preserved when rollback fails", staged.rollbackRoot.exists())
        assertEquals(
            "ORIGINAL_PRE_RESTORE",
            File(staged.rollbackRoot, "vault/notes/original.enc").readText()
        )
    }

    @Test
    fun `encrypted export rejects archive exceeding shared legacy decrypt budget before publish while plaintext succeeds`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("budget-item", "Budget Check"))
        val rawFile = File(context.filesDir, "vault/notes/incompressible_6mib.enc")
        writeIncompressibleBytes(rawFile, 6L * 1024L * 1024L, seed = 777L)

        // 10 MiB available heap -> 4.5 MiB legacy decrypt ceiling (shared between export preflight and restore)
        val lowHeapManager = BackupRestoreManager(
            context = context,
            availableHeapProvider = { 10L * 1024L * 1024L }
        )
        val vm = SettingsViewModel(
            context = context,
            securityPreferences = SecurityPreferences(context),
            backupRestoreManager = lowHeapManager
        )

        val existingEncryptedBackup = File(workDir, "existing_encrypted.zip").apply {
            writeText("PREVIOUS_ENCRYPTED_BACKUP_UNTOUCHED")
        }
        val encExportResult = vm.runExportBackup("StrongPass!9", existingEncryptedBackup)
        assertTrue("Oversized legacy encrypted export must fail preflight", encExportResult.isFailure)
        assertTrue(
            "Expected ArchiveBoundsExceeded but got ${encExportResult.exceptionOrNull()}",
            encExportResult.exceptionOrNull() is BackupRestoreError.ArchiveBoundsExceeded
        )
        assertEquals(
            "Existing backup file must not be touched when preflight rejects",
            "PREVIOUS_ENCRYPTED_BACKUP_UNTOUCHED",
            existingEncryptedBackup.readText()
        )
        assertTrue(
            "No export staging remnants should remain after preflight rejection",
            BackupRestoreManager.resolveExportStagingParent(context).listFiles()?.toList().orEmpty().isEmpty()
        )

        // Plaintext export of the exact same payload does not hit AES-GCM heap buffering and succeeds
        val plainBackup = File(workDir, "plain_allowed.zip")
        val plainExportResult = vm.runExportBackup("", plainBackup)
        assertTrue("Plaintext export should succeed cleanly: ${plainExportResult.exceptionOrNull()}", plainExportResult.isSuccess)
        assertTrue(plainBackup.length() > 6L * 1024L * 1024L)
    }

    @Test
    fun `export publication retains previous backup on publish failure or cancellation and replaces safely on success`() = runBlocking {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleEntity("pub-item", "Publication Safety"))
        File(context.filesDir, "vault/notes/pub.enc").apply {
            parentFile?.mkdirs()
            writeText("FRESH_VAULT_CONTENT")
        }

        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val destination = File(workDir, "existing_backup.zip")
        val sentinelBytes = "ORIGINAL_PRIOR_BACKUP_SENTINEL".toByteArray()
        destination.writeBytes(sentinelBytes)

        // 1. Write/publish failure retains prior backup bytes intact
        val failResult = viewModel.runExportBackup(
            password = "PubPass!1",
            destinationFile = destination,
            beforeExportPublishHook = {
                throw IOException("Simulated publish interruption")
            }
        )
        assertTrue(failResult.isFailure)
        assertTrue("Previous backup must remain intact on failure", destination.exists())
        assertArrayEquals(sentinelBytes, destination.readBytes())

        // 2. Cancellation before/during publish retains prior backup bytes intact
        var caughtCancel = false
        try {
            viewModel.runExportBackup(
                password = "PubPass!1",
                destinationFile = destination,
                beforeExportPublishHook = {
                    throw CancellationException("Simulated user cancellation")
                }
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("Expected CancellationException to propagate", caughtCancel)
        assertTrue("Previous backup must remain intact after cancellation", destination.exists())
        assertArrayEquals(sentinelBytes, destination.readBytes())

        // 3. Normal overwrite succeeds without leftover temp/stash files and round-trips through restore validation
        val successResult = viewModel.runExportBackup("PubPass!1", destination)
        assertTrue("Valid overwrite export must succeed", successResult.isSuccess)
        val staged = BackupRestoreManager(context).prepareStagedRestore(
            backupFile = destination,
            password = "PubPass!1",
            liveDbDir = File(workDir, "verify_db").apply { mkdirs() },
            liveVaultRoot = File(workDir, "verify_vault").apply { mkdirs() }
        ).getOrThrow()
        assertTrue(staged.stagedRelativePaths().contains("vault/notes/pub.enc"))
        staged.cleanup()

        val leftoverDestTemps = workDir.listFiles { _, name ->
            name.endsWith(".tmp") || name.endsWith(".prev")
        }?.toList().orEmpty()
        assertTrue("No temp or stash files should remain next to published backup", leftoverDestTemps.isEmpty())
    }

    @Test
    fun `duplicate restore submissions are rejected and ViewModel DAOs rebind across failed rollback and replacement`() = runBlocking {
        // 1. Seed initial state -> export Backup A
        val dbA = VaultDatabase.getInstance(context)
        dbA.vaultDao().insertOrUpdateItem(sampleEntity("item-A", "Vault Item A"))
        File(context.filesDir, "vault/notes/a.enc").apply {
            parentFile?.mkdirs()
            writeText("CONTENT_A")
        }
        val settingsVm = SettingsViewModel.Factory(context).create(SettingsViewModel::class.java)
        val backupA = File(workDir, "backup_a.zip")
        assertTrue(settingsVm.runExportBackup("", backupA).isSuccess)

        // 2. Mutate live state to State B and create live ViewModels BEFORE any restore
        dbA.vaultDao().deleteItemById("item-A")
        dbA.vaultDao().insertOrUpdateItem(sampleEntity("item-B", "Vault Item B"))
        File(context.filesDir, "vault/notes/a.enc").delete()
        File(context.filesDir, "vault/notes/b.enc").apply {
            parentFile?.mkdirs()
            writeText("CONTENT_B")
        }
        dbA.auditLogDao().insertLog(
            com.example.data.storage.db.AuditLogEntity(
                id = "audit-b",
                timestamp = 1_700_000_000_000L,
                eventType = AuditEventType.ITEM_IMPORTED.name,
                description = "Live State B Log",
                actorId = "local",
                severity = AuditLogSeverity.INFO.name,
                metadataJson = null
            )
        )

        val auditVm = AuditCenterViewModel.Factory(context).create(AuditCenterViewModel::class.java)
        val healthVm = StorageHealthDashboardViewModel.Factory(context).create(StorageHealthDashboardViewModel::class.java)
        val stubEncryption = object : EncryptionService {
            override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> = Result.success(plaintext.copyOf())
            override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> = Result.success(ciphertext.copyOf())
            override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
            override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
            override fun getSecurityProfileVersion(): Int = 1
            override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
        }
        val liveVaultDao = VaultDatabase.liveVaultDao(context)
        val liveAuditDao = VaultDatabase.liveAuditLogDao(context)
        val storageService = StorageServiceImpl(context)
        val metadataService = MetadataServiceImpl(liveVaultDao)
        val integrityService = IntegrityServiceImpl(storageService, metadataService, stubEncryption)
        val trashService = TrashServiceImpl(liveVaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(liveAuditDao, context)
        val storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = stubEncryption,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )
        val searchVm = UniversalSearchViewModel(
            storageRepository = storageRepository,
            metadataService = metadataService,
            securityPreferences = SecurityPreferences(context),
            sessionManager = SessionManager.getInstance(context),
            auditLogService = auditLogService
        )
        val aiVm = AiAssistantViewModel.Factory(context).create(AiAssistantViewModel::class.java)

        // Observe AuditCenterViewModel logs continuously across Room close/rollback/replace
        val observedAuditDescriptions = mutableListOf<List<String>>()
        val auditCollector = launch(Dispatchers.Main) {
            auditVm.filteredLogs.collect { logs ->
                observedAuditDescriptions.add(logs.map { it.description })
            }
        }
        withTimeout(3_000) {
            auditVm.filteredLogs.first { logs -> logs.any { it.description == "Live State B Log" } }
        }

        // 3. Run a FAILED restore that closes Room and rolls back -> verify DB rebound AND failed outcome preserved
        val rollbackOutcome = settingsVm.runImportBackupDetailed(
            password = "",
            backupFile = backupA,
            postRestoreVerifyHook = {
                throw IllegalStateException("Forced verification failure after DB reopen")
            }
        )
        assertTrue("Failed restore must stay Result.failure", rollbackOutcome.result.isFailure)
        assertTrue("Rollback after DB close must mark databaseRebound = true", rollbackOutcome.databaseRebound)

        // Stale DAO holders created BEFORE restore must still work cleanly on the rolled-back DB
        withTimeout(3_000) {
            val postRollbackLogs = auditVm.filteredLogs.first { logs ->
                logs.any { it.description == "Live State B Log" }
            }
            assertTrue(postRollbackLogs.any { it.id == "audit-b" })
        }
        healthVm.loadHealthAndStats()
        withTimeout(3_000) {
            val stats = healthVm.vaultStatistics.first { it != null }
            assertEquals(1, stats?.totalItemCount)
        }
        assertTrue(aiVm.postureState.value is com.example.ui.ai.PostureUiState.Idle)
        SessionManager.getInstance(context).apply {
            startApplicationSession()
            startVaultSession()
        }
        searchVm.setSearchQuery("Item B")
        withTimeout(3_000) {
            val searchHits = searchVm.searchResults.first { map ->
                map[VaultCategoryType.NOTES]?.any { it.id == "item-B" } == true
            }
            assertTrue(searchHits[VaultCategoryType.NOTES]?.any { it.id == "item-B" } == true)
        }

        // 4. Now verify duplicate importBackup() submissions are rejected without queuing a second restore
        val secondResult = CompletableDeferred<Result<Unit>>()
        val firstResult = CompletableDeferred<Result<Unit>>()
        val firstReboundCount = AtomicInteger(0)

        settingsVm.importBackup("", backupA, onDatabaseRebound = { firstReboundCount.incrementAndGet() }) {
            firstResult.complete(it)
        }
        settingsVm.importBackup("", backupA) {
            secondResult.complete(it)
        }

        val duplicateOutcome = secondResult.await()
        assertTrue("Second concurrent restore submission must be rejected immediately", duplicateOutcome.isFailure)
        val primaryOutcome = firstResult.await()
        assertTrue("Primary restore submission should succeed: ${primaryOutcome.exceptionOrNull()}", primaryOutcome.isSuccess)
        assertEquals("Successful restore invokes onComplete instead of failure-rebound hook", 0, firstReboundCount.get())

        // After full replacement with Backup A, live AuditLogDao observer emits restored state cleanly
        withTimeout(3_000) {
            val postRestoreLogs = auditVm.filteredLogs.first { logs ->
                logs.any { it.eventType == AuditEventType.ITEM_RESTORED }
            }
            assertTrue(postRestoreLogs.any { it.eventType == AuditEventType.ITEM_RESTORED })
        }
        assertEquals(listOf("item-A"), VaultDatabase.getInstance(context).vaultDao().getAllItemsSync().map { it.id })

        auditCollector.cancel()
        searchVm.clearSearchSessionState()
    }

    @Test
    fun `SettingsScreen disables Restore Now and Purge during active operations and never calls onRestoreCompleted on failure`() {
        val prefs = SecurityPreferences(context)
        val vm = SettingsViewModel(context, prefs, null)

        val backupDir = File(context.getExternalFilesDir(null), "backups").apply { mkdirs() }
        File(backupDir, "synthetic_test.zip").writeText("not-a-valid-zip")

        val isRestoreInProgressField = SettingsViewModel::class.java.getDeclaredField("_isRestoreInProgress").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val restoreFlow = isRestoreInProgressField.get(vm) as MutableStateFlow<Boolean>

        var completedCalled = 0
        var reboundCalled = 0

        composeTestRule.setContent {
            SettingsScreen(
                viewModel = vm,
                onBackClicked = {},
                onRestoreCompleted = { completedCalled++ },
                onRestoreDatabaseRebound = { reboundCalled++ }
            )
        }

        // Purge button is enabled initially
        composeTestRule.onNodeWithTag("settings_purge_caches_btn").performScrollTo().assertIsEnabled()

        // Open Restore dialog and select synthetic file
        composeTestRule.onNodeWithTag("settings_import_restore_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            composeTestRule.onAllNodesWithText("Choose Backup File").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Choose Backup File").performClick()
        composeTestRule.onNodeWithText("synthetic_test.zip").performClick()
        composeTestRule.onNodeWithTag("restore_confirm_button").assertIsEnabled()

        // Simulate active restore state: confirm button & cancel button must become disabled
        composeTestRule.runOnUiThread {
            restoreFlow.value = true
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("restore_confirm_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("restore_cancel_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("settings_purge_caches_btn").assertIsNotEnabled()

        // Re-enable and click Restore Now on invalid zip -> must fail cleanly WITHOUT invoking onRestoreCompleted
        composeTestRule.runOnUiThread {
            restoreFlow.value = false
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("restore_confirm_button").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            !vm.isRestoreInProgress.value
        }
        assertEquals("Failed restore must never invoke onRestoreCompleted", 0, completedCalled)
        assertEquals("Rejected pre-commit archive did not reopen DB", 0, reboundCalled)
    }
}

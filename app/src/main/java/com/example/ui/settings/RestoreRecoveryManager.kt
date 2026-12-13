package com.example.ui.settings

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.StorageServiceImpl
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class StartupRecoveryBlockedException(
    override val message: String,
    override val cause: Throwable? = null
) : IllegalStateException(message, cause)

internal sealed interface StartupRecoveryOutcome {
    data object Clean : StartupRecoveryOutcome
    data class Recovered(val operationId: String, val previousState: RestoreJournalState) : StartupRecoveryOutcome
}

object RestoreRecoveryManager {

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26SymlinkHelper {
        fun isSymlink(file: File): Boolean {
            val path = file.toPath()
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)
        }

        fun ensureNoSymlinks(baseDir: File, targetFile: File) {
            val basePath = baseDir.toPath().normalize()
            val targetPath = targetFile.toPath().normalize()
            if (!targetPath.startsWith(basePath)) {
                throw BackupRestoreError.UnsafeArchivePath("Resolved recovery path escapes permitted directory boundary.")
            }
            if (Files.exists(basePath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(basePath)) {
                throw BackupRestoreError.UnsafeArchivePath("Recovery base directory cannot be a symbolic link.")
            }
            var current = basePath
            val relative = basePath.relativize(targetPath)
            for (part in relative) {
                val partName = part.toString()
                if (partName.isEmpty() || partName == ".") continue
                current = current.resolve(part)
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                    throw BackupRestoreError.UnsafeArchivePath("Recovery target path traverses a symbolic link.")
                }
            }
        }
    }

    private data class InspectedStage(
        val stageDir: File,
        val journal: RestoreJournalRecord
    )

    private val recoveryLock = Any()

    @Volatile
    private var latchedFailure: StartupRecoveryBlockedException? = null

    @Volatile
    private var cleanVerified: Boolean = false

    private val inProcessRestoreDepth = AtomicInteger(0)

    private val internalVerificationDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    internal fun <T> withVerificationBypass(block: () -> T): T {
        val prev = internalVerificationDepth.get() ?: 0
        internalVerificationDepth.set(prev + 1)
        return try {
            block()
        } finally {
            if (prev <= 0) {
                internalVerificationDepth.remove()
            } else {
                internalVerificationDepth.set(prev)
            }
        }
    }

    internal fun beginInProcessRestore(context: Context) {
        ensureReconciledOrThrow(context)
        inProcessRestoreDepth.incrementAndGet()
    }

    internal fun endInProcessRestore() {
        val next = inProcessRestoreDepth.decrementAndGet()
        if (next < 0) {
            inProcessRestoreDepth.set(0)
        }
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(recoveryLock) {
            latchedFailure = null
            cleanVerified = false
            inProcessRestoreDepth.set(0)
            internalVerificationDepth.remove()
        }
    }

    internal fun reconcileOnStartup(context: Context): Result<StartupRecoveryOutcome> {
        return try {
            val outcome = ensureReconciledOrGetOutcome(context)
            Result.success(outcome)
        } catch (e: StartupRecoveryBlockedException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(StartupRecoveryBlockedException("Startup restore recovery blocked: ${e.message}", e))
        }
    }

    internal fun ensureReconciledOrThrow(context: Context) {
        ensureReconciledOrGetOutcome(context)
    }

    private fun ensureReconciledOrGetOutcome(context: Context): StartupRecoveryOutcome {
        if ((internalVerificationDepth.get() ?: 0) > 0) {
            return StartupRecoveryOutcome.Clean
        }
        latchedFailure?.let { throw it }
        if (inProcessRestoreDepth.get() > 0) {
            return StartupRecoveryOutcome.Clean
        }

        val appContext = context.applicationContext
        if (cleanVerified && !hasPendingStagingEntries(appContext)) {
            return StartupRecoveryOutcome.Clean
        }

        synchronized(recoveryLock) {
            if ((internalVerificationDepth.get() ?: 0) > 0) {
                return StartupRecoveryOutcome.Clean
            }
            latchedFailure?.let { throw it }
            if (inProcessRestoreDepth.get() > 0) {
                return StartupRecoveryOutcome.Clean
            }
            if (cleanVerified && !hasPendingStagingEntries(appContext)) {
                return StartupRecoveryOutcome.Clean
            }

            return try {
                val outcome = reconcileInternal(appContext)
                cleanVerified = true
                outcome
            } catch (blocked: StartupRecoveryBlockedException) {
                latchedFailure = blocked
                cleanVerified = false
                throw blocked
            } catch (t: Throwable) {
                val blocked = StartupRecoveryBlockedException(
                    "Backup recovery verification failed closed; recovery evidence preserved. ${t.message ?: ""}".trim(),
                    t
                )
                latchedFailure = blocked
                cleanVerified = false
                throw blocked
            }
        }
    }

    private fun hasPendingStagingEntries(appContext: Context): Boolean {
        val protectedStaging = BackupRestoreManager.resolveRestoreStagingParent(appContext)
        if (protectedStaging.exists()) {
            if (!protectedStaging.isDirectory || isSymbolicLink(protectedStaging)) return true
            if (protectedStaging.listFiles()?.isNotEmpty() == true) return true
        }
        val legacyCacheStaging = File(appContext.cacheDir, BackupRestoreManager.STAGING_PARENT_DIR)
        if (legacyCacheStaging.exists()) {
            if (!legacyCacheStaging.isDirectory || isSymbolicLink(legacyCacheStaging)) return true
            if (legacyCacheStaging.listFiles()?.isNotEmpty() == true) return true
        }
        return false
    }

    private fun reconcileInternal(appContext: Context): StartupRecoveryOutcome {
        val protectedBase = BackupRestoreManager.resolveProtectedWorkspaceBase(appContext)
        val primaryStagingRoot = BackupRestoreManager.resolveRestoreStagingParent(appContext)
        val legacyCacheStagingRoot = File(appContext.cacheDir, BackupRestoreManager.STAGING_PARENT_DIR)

        ensureNoSymlinks(protectedBase, protectedBase)
        ensureNoSymlinks(appContext.cacheDir, appContext.cacheDir)

        if (legacyCacheStagingRoot.exists()) {
            ensureNoSymlinks(appContext.cacheDir, legacyCacheStagingRoot)
            if (!legacyCacheStagingRoot.isDirectory) {
                throw StartupRecoveryBlockedException(
                    "Legacy restore staging path is not a directory; evidence preserved."
                )
            }
            val legacyChildren = legacyCacheStagingRoot.listFiles()?.toList().orEmpty()
            if (legacyChildren.isNotEmpty()) {
                throw StartupRecoveryBlockedException(
                    "Retained legacy restore or rollback artifacts detected in cache staging; evidence preserved."
                )
            }
        }

        if (!primaryStagingRoot.exists()) {
            return StartupRecoveryOutcome.Clean
        }
        ensureNoSymlinks(protectedBase, primaryStagingRoot)
        if (!primaryStagingRoot.isDirectory) {
            throw StartupRecoveryBlockedException(
                "Protected restore staging path is not a directory; evidence preserved."
            )
        }

        val stageChildren = primaryStagingRoot.listFiles()?.toList().orEmpty()
        if (stageChildren.isEmpty()) {
            return StartupRecoveryOutcome.Clean
        }

        val expectedLiveDbDir = (appContext.getDatabasePath("vault_metadata.db").parentFile ?: appContext.filesDir).canonicalFile
        val expectedLiveVaultRoot = File(appContext.filesDir, "vault").canonicalFile
        ensureNoSymlinks(expectedLiveDbDir, expectedLiveDbDir)
        ensureNoSymlinks(expectedLiveVaultRoot, expectedLiveVaultRoot)

        val inspectedStages = mutableListOf<InspectedStage>()
        for (child in stageChildren) {
            if (isSymbolicLink(child) || !child.isDirectory || !child.name.startsWith("stage_")) {
                throw StartupRecoveryBlockedException(
                    "Unrecognized or legacy restore artifact '${child.name}' retained without valid journal; evidence preserved."
                )
            }
            val journalFile = File(child, BackupRestoreJournal.JOURNAL_FILE_NAME)
            val journalTempFile = File(child, BackupRestoreJournal.JOURNAL_TEMP_FILE_NAME)
            if (!journalFile.exists()) {
                throw StartupRecoveryBlockedException(
                    "Retained restore/rollback directory '${child.name}' is missing its recovery journal; evidence preserved."
                )
            }
            val parsedJournal = try {
                BackupRestoreJournal.readAndVerify(journalFile, expectedOperationId = child.name)
            } catch (e: Exception) {
                throw StartupRecoveryBlockedException(
                    "Recovery journal validation failed for '${child.name}'; evidence preserved.",
                    e
                )
            }
            if (journalTempFile.exists() && parsedJournal.state.isTerminal) {
                throw StartupRecoveryBlockedException(
                    "Ambiguous temporary journal leftover detected alongside terminal state in '${child.name}'; evidence preserved."
                )
            }
            if (parsedJournal.liveDbDirPath != expectedLiveDbDir.path ||
                parsedJournal.liveVaultRootPath != expectedLiveVaultRoot.path
            ) {
                throw StartupRecoveryBlockedException(
                    "Recovery journal targets do not match application sandbox paths; evidence preserved."
                )
            }
            inspectedStages.add(InspectedStage(stageDir = child, journal = parsedJournal))
        }

        val nonTerminalStages = inspectedStages.filter { !it.journal.state.isTerminal }
        if (nonTerminalStages.size > 1) {
            throw StartupRecoveryBlockedException(
                "Ambiguous recovery state: multiple incomplete restore journals present; evidence preserved."
            )
        }

        var recoveredOutcome: StartupRecoveryOutcome = StartupRecoveryOutcome.Clean
        for (stage in inspectedStages) {
            val state = stage.journal.state
            when (state) {
                RestoreJournalState.VERIFIED,
                RestoreJournalState.ROLLED_BACK,
                RestoreJournalState.STAGED,
                RestoreJournalState.ROLLBACK_READY -> {
                    // Verified terminal states or strictly pre-mutation states: live files were never
                    // mutated or were already verified cleanly, so clean staging safely.
                    deleteStageDirectoryOrThrow(stage.stageDir)
                }
                RestoreJournalState.COMMITTING,
                RestoreJournalState.RECOVERING -> {
                    recoverInterruptedCommitOrRollback(
                        appContext = appContext,
                        stageDir = stage.stageDir,
                        initialJournal = stage.journal,
                        liveDbDir = expectedLiveDbDir,
                        liveVaultRoot = expectedLiveVaultRoot
                    )
                    recoveredOutcome = StartupRecoveryOutcome.Recovered(
                        operationId = stage.journal.operationId,
                        previousState = state
                    )
                }
            }
        }
        return recoveredOutcome
    }

    private fun recoverInterruptedCommitOrRollback(
        appContext: Context,
        stageDir: File,
        initialJournal: RestoreJournalRecord,
        liveDbDir: File,
        liveVaultRoot: File
    ) {
        val rollbackRoot = File(stageDir, "rollback")
        if (!rollbackRoot.exists() || !rollbackRoot.isDirectory || isSymbolicLink(rollbackRoot)) {
            throw StartupRecoveryBlockedException(
                "Rollback snapshot directory is missing or invalid for '${initialJournal.operationId}'; evidence preserved."
            )
        }
        val rollbackDbDir = File(rollbackRoot, "databases")
        val rollbackVaultDir = File(rollbackRoot, "vault")
        ensureNoSymlinks(rollbackRoot, rollbackDbDir)
        ensureNoSymlinks(rollbackRoot, rollbackVaultDir)
        if ((rollbackDbDir.exists() && !rollbackDbDir.isDirectory) ||
            (rollbackVaultDir.exists() && !rollbackVaultDir.isDirectory)
        ) {
            throw StartupRecoveryBlockedException(
                "Rollback snapshot subdirectory structure is invalid; evidence preserved."
            )
        }

        // 1. Validate every file in the rollback manifest AND verify no extra unexpected files exist
        verifyRollbackSnapshotComplete(rollbackDbDir, rollbackVaultDir, initialJournal.rollbackEntries)

        // 2. Check live destination directories and available storage headroom before modifying live files
        if (liveDbDir.exists() && !liveDbDir.isDirectory) {
            throw StartupRecoveryBlockedException("Live database path is not a directory during recovery.")
        }
        if (liveVaultRoot.exists() && !liveVaultRoot.isDirectory) {
            throw StartupRecoveryBlockedException("Live vault path is not a directory during recovery.")
        }
        val requiredBytes = initialJournal.rollbackEntries.sumOf { it.sizeBytes }
        BackupRestoreManager(appContext).apply {
            ensureSufficientStorage(liveDbDir, requiredBytes)
            ensureSufficientStorage(liveVaultRoot, requiredBytes)
        }

        // 3. Persist idempotent RECOVERING state before mutating live state
        var activeJournal = initialJournal
        if (activeJournal.state != RestoreJournalState.RECOVERING) {
            activeJournal = activeJournal.copy(
                state = RestoreJournalState.RECOVERING,
                updatedAtEpochMs = maxOf(System.currentTimeMillis(), activeJournal.updatedAtEpochMs)
            )
            BackupRestoreJournal.writeAtomic(stageDir, activeJournal)
        }

        // 4. Close Room cleanly, clear stale WAL/SHM and partial live files, then restore verified snapshot
        VaultDatabase.closeAndClearInstance()

        if (!liveDbDir.exists() && !liveDbDir.mkdirs()) {
            throw IOException("Failed to prepare live database directory during startup recovery.")
        }
        if (!liveVaultRoot.exists() && !liveVaultRoot.mkdirs()) {
            throw IOException("Failed to prepare live vault directory during startup recovery.")
        }
        ensureNoSymlinks(liveDbDir, liveDbDir)
        ensureNoSymlinks(liveVaultRoot, liveVaultRoot)

        clearLiveDatabaseFiles(liveDbDir)
        clearDirectoryChildren(liveVaultRoot)

        for (entry in activeJournal.rollbackEntries) {
            val segments = entry.relativeSegments()
            val srcBase = if (entry.category == RestoreDestinationCategory.DATABASE) rollbackDbDir else rollbackVaultDir
            val dstBase = if (entry.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
            val srcFile = resolveContainedFile(srcBase, segments)
            val dstFile = resolveContainedFile(dstBase, segments)
            dstFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IOException("Failed to create parent directory during startup recovery.")
                }
            }
            val verifiedDst = resolveContainedFile(dstBase, segments)
            val (writtenBytes, writtenHash) = copyFileAndSyncAndHash(srcFile, verifiedDst)
            if (writtenBytes != entry.sizeBytes || writtenHash != entry.sha256) {
                throw StartupRecoveryBlockedException(
                    "Recovered file verification mismatch for '${entry.relativePath}'; evidence preserved."
                )
            }
        }

        // Verify no stale WAL/SHM sidecar exists in live DB directory outside verified rollback manifest
        val expectedDbNames = activeJournal.rollbackEntries
            .filter { it.category == RestoreDestinationCategory.DATABASE }
            .map { it.relativePath }
            .toSet()
        for (dbName in BackupRestoreManager.ALLOWED_DATABASE_FILES) {
            val liveDbFile = File(liveDbDir, dbName)
            if (dbName !in expectedDbNames && liveDbFile.exists()) {
                throw StartupRecoveryBlockedException(
                    "Unexpected database sidecar '$dbName' present after startup recovery; evidence preserved."
                )
            }
        }

        // 5. Verify recovered Room database before marking ROLLED_BACK (avoiding recursive startup gate)
        if (activeJournal.rollbackDatabasePresent) {
            verifyRecoveredRoomDatabase(appContext)
        }
        StorageServiceImpl.resetCoordinatorForVault(liveVaultRoot)

        // 6. Mark ROLLED_BACK durably and remove completed staging directory
        val completedJournal = activeJournal.copy(
            state = RestoreJournalState.ROLLED_BACK,
            updatedAtEpochMs = maxOf(System.currentTimeMillis(), activeJournal.updatedAtEpochMs)
        )
        BackupRestoreJournal.writeAtomic(stageDir, completedJournal)
        deleteStageDirectoryOrThrow(stageDir)
    }

    private fun verifyRecoveredRoomDatabase(appContext: Context) {
        withVerificationBypass {
            val db = VaultDatabase.getInstanceForRestoreVerification(appContext)
            try {
                val sqliteDb = db.openHelper.writableDatabase
                val quickCheckOk = sqliteDb.query("PRAGMA quick_check").use { cursor ->
                    cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
                }
                if (!quickCheckOk) {
                    throw StartupRecoveryBlockedException("Recovered Room database failed SQLite quick check.")
                }
                sqliteDb.query("SELECT COUNT(*) FROM vault_items").use { cursor ->
                    if (!cursor.moveToFirst()) {
                        throw StartupRecoveryBlockedException("Recovered Room database schema query failed.")
                    }
                }
                VaultDatabase.checkpointIfOpen(appContext)
            } finally {
                VaultDatabase.closeAndClearInstance()
            }
        }
    }

    private fun verifyRollbackSnapshotComplete(
        rollbackDbDir: File,
        rollbackVaultDir: File,
        manifest: List<JournalFileEntry>
    ) {
        val expectedDbPaths = HashSet<String>()
        val expectedVaultPaths = HashSet<String>()

        for (entry in manifest) {
            val segments = entry.relativeSegments()
            val baseDir = if (entry.category == RestoreDestinationCategory.DATABASE) {
                expectedDbPaths.add(entry.relativePath)
                rollbackDbDir
            } else {
                expectedVaultPaths.add(entry.relativePath)
                rollbackVaultDir
            }
            val file = resolveContainedFile(baseDir, segments)
            if (!file.exists() || !file.isFile || isSymbolicLink(file)) {
                throw StartupRecoveryBlockedException(
                    "Rollback snapshot entry missing or invalid: '${entry.relativePath}'; evidence preserved."
                )
            }
            val (actualBytes, actualSha256) = BackupRestoreJournal.sha256AndLength(file)
            if (actualBytes != entry.sizeBytes || actualSha256 != entry.sha256) {
                throw StartupRecoveryBlockedException(
                    "Rollback snapshot checksum or length mismatch for '${entry.relativePath}'; evidence preserved."
                )
            }
        }

        val actualDbPaths = collectRelativeRegularFiles(rollbackDbDir, rollbackDbDir)
        if (actualDbPaths != expectedDbPaths) {
            throw StartupRecoveryBlockedException(
                "Rollback database snapshot files do not match manifest; evidence preserved."
            )
        }
        val actualVaultPaths = collectRelativeRegularFiles(rollbackVaultDir, rollbackVaultDir)
        if (actualVaultPaths != expectedVaultPaths) {
            throw StartupRecoveryBlockedException(
                "Rollback vault snapshot files do not match manifest; evidence preserved."
            )
        }
    }

    private fun collectRelativeRegularFiles(rootDir: File, currentDir: File): Set<String> {
        if (!currentDir.exists()) return emptySet()
        ensureNoSymlinks(rootDir, currentDir)
        val results = HashSet<String>()
        val rootPathLen = rootDir.canonicalPath.length
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (isSymbolicLink(child)) {
                    throw StartupRecoveryBlockedException("Rollback snapshot contains symbolic link '${child.name}'.")
                }
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    val rel = child.canonicalPath.substring(rootPathLen).trimStart(File.separatorChar)
                        .replace(File.separatorChar, '/')
                    results.add(rel)
                } else {
                    throw StartupRecoveryBlockedException("Rollback snapshot contains unsupported file type '${child.name}'.")
                }
            }
        }
        walk(currentDir)
        return results
    }

    private fun resolveContainedFile(rootDir: File, segments: List<String>): File {
        ensureNoSymlinks(rootDir, rootDir)
        var current = rootDir
        for ((index, segment) in segments.withIndex()) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw BackupRestoreError.UnsafeArchivePath("Recovery path contains unsafe segment.")
            }
            current = File(current, segment)
            ensureNoSymlinks(rootDir, current)
            if (index < segments.lastIndex && current.exists() && !current.isDirectory) {
                throw BackupRestoreError.ArchiveCollision("Recovery path traverses non-directory entry.")
            }
        }
        val canonicalRoot = rootDir.canonicalFile
        val canonicalTarget = current.canonicalFile
        val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) canonicalRoot.path else canonicalRoot.path + File.separator
        if (!canonicalTarget.path.startsWith(rootPrefix)) {
            throw BackupRestoreError.UnsafeArchivePath("Resolved recovery path escapes permitted root.")
        }
        if (current.exists() && current.isDirectory) {
            throw BackupRestoreError.ArchiveCollision("Recovery target conflicts with an existing directory.")
        }
        return current
    }

    private fun clearLiveDatabaseFiles(liveDbDir: File) {
        for (dbName in BackupRestoreManager.ALLOWED_DATABASE_FILES) {
            val target = File(liveDbDir, dbName)
            if (isSymbolicLink(target)) {
                if (!target.delete()) {
                    throw IOException("Failed to remove symbolic link in live database directory: ${target.name}")
                }
                continue
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Failed to remove stale database file ${target.name}")
            }
        }
    }

    private fun clearDirectoryChildren(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (isSymbolicLink(child)) {
                if (!child.delete()) {
                    throw IOException("Failed to remove symbolic link in live vault directory.")
                }
            } else if (!child.deleteRecursively()) {
                throw IOException("Failed to clear partial vault entry ${child.name}")
            }
        }
    }

    private fun copyFileAndSyncAndHash(source: File, destination: File): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BackupRestoreManager.COPY_BUFFER_SIZE)
        var totalBytes = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    totalBytes += read
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
                output.flush()
                output.fd.sync()
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return totalBytes to hex
    }

    private fun deleteStageDirectoryOrThrow(stageDir: File) {
        if (stageDir.exists() && !stageDir.deleteRecursively()) {
            throw StartupRecoveryBlockedException("Failed to clean completed recovery directory '${stageDir.name}'.")
        }
    }

    private fun isSymbolicLink(file: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26SymlinkHelper.isSymlink(file)
        } else {
            false
        }
    }

    private fun ensureNoSymlinks(baseDir: File, targetFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26SymlinkHelper.ensureNoSymlinks(baseDir, targetFile)
        }
    }
}

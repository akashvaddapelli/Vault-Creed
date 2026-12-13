package com.example.ui.settings

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

sealed class BackupRestoreError(
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause) {
    class InvalidBackupFile(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class DecryptionFailed(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class InvalidArchiveFormat(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class ArchiveBoundsExceeded(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class InsufficientStorage(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class UnsafeArchivePath(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class ArchiveCollision(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
    class CommitFailed(message: String, cause: Throwable? = null) : BackupRestoreError(message, cause)
}

enum class RestoreDestinationCategory {
    DATABASE,
    VAULT
}

internal data class ValidatedArchiveEntry(
    val zipEntry: ZipEntry,
    val category: RestoreDestinationCategory,
    val relativeSegments: List<String>,
    val isDirectory: Boolean
)

internal data class StagedRestoreFile(
    val category: RestoreDestinationCategory,
    val relativeSegments: List<String>,
    val stagedFile: File,
    val sizeBytes: Long,
    val sha256: String
)

class BackupRestoreManager(
    private val context: Context,
    private val maxBackupFileBytes: Long = MAX_BACKUP_FILE_BYTES,
    private val maxEntryCount: Int = MAX_ENTRY_COUNT,
    private val maxEntryUncompressedBytes: Long = MAX_ENTRY_UNCOMPRESSED_BYTES,
    private val maxTotalUncompressedBytes: Long = MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val storageHeadroomBytes: Long = MIN_STORAGE_HEADROOM_BYTES,
    private val availableStorageProvider: (File) -> Long = { dir -> resolveExistingStorageDir(dir).usableSpace },
    private val availableHeapProvider: () -> Long = { defaultAvailableHeapBytes() }
) {

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26SymlinkChecker {
        fun ensureNoSymlinks(baseDir: File, targetFile: File) {
            val basePath = baseDir.toPath().normalize()
            val targetPath = targetFile.toPath().normalize()
            if (!targetPath.startsWith(basePath)) {
                throw BackupRestoreError.UnsafeArchivePath("Resolved path escapes permitted directory boundary.")
            }
            if (Files.exists(basePath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(basePath)) {
                throw BackupRestoreError.UnsafeArchivePath("Destination root cannot be a symbolic link.")
            }
            var current = basePath
            val relative = basePath.relativize(targetPath)
            for (part in relative) {
                val partName = part.toString()
                if (partName.isEmpty() || partName == ".") continue
                current = current.resolve(part)
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                    throw BackupRestoreError.UnsafeArchivePath("Target path traverses a symbolic link.")
                }
            }
        }

        fun isSymbolicLink(file: File): Boolean {
            val path = file.toPath()
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)
        }
    }

    class StagedRestore internal constructor(
        internal val stagingRoot: File,
        private val stagedFiles: List<StagedRestoreFile>,
        private var journalRecord: RestoreJournalRecord,
        private val boundaryValidator: (File, List<String>, Boolean) -> File,
        private val symlinkChecker: (File, File) -> Unit,
        private val isSymlinkChecker: (File) -> Boolean,
        private val storageChecker: (File, Long) -> Unit
    ) {
        val fileCount: Int get() = stagedFiles.size
        internal val rollbackRoot = File(stagingRoot, "rollback")
        private var rollbackSnapshotCreated = false
        private var commitFinishedSuccessfully = false
        private var commitVerified = false
        private var rollbackCompleted = false
        @Volatile
        var recoveryArtifactsRetained: Boolean = false
            private set

        fun stagedRelativePaths(): Set<String> {
            return stagedFiles.map { entry ->
                val prefix = if (entry.category == RestoreDestinationCategory.DATABASE) "databases" else "vault"
                "$prefix/${entry.relativeSegments.joinToString("/")}"
            }.toSet()
        }

        private fun persistJournalTransition(
            newState: RestoreJournalState,
            rollbackDatabasePresent: Boolean = journalRecord.rollbackDatabasePresent,
            rollbackEntries: List<JournalFileEntry> = journalRecord.rollbackEntries
        ) {
            val now = maxOf(System.currentTimeMillis(), journalRecord.updatedAtEpochMs)
            val updated = journalRecord.copy(
                state = newState,
                updatedAtEpochMs = now,
                rollbackDatabasePresent = rollbackDatabasePresent,
                rollbackEntries = rollbackEntries
            )
            BackupRestoreJournal.writeAtomic(stagingRoot, updated)
            journalRecord = updated
        }

        internal fun markCommitVerified() {
            if (!commitFinishedSuccessfully) {
                throw BackupRestoreError.CommitFailed("Cannot mark restore verified before live commit finishes.")
            }
            val liveDbDir = File(journalRecord.liveDbDirPath)
            val liveVaultRoot = File(journalRecord.liveVaultRootPath)
            verifyLiveTargetsMatchManifest(
                entries = journalRecord.targetEntries,
                liveDbDir = liveDbDir,
                liveVaultRoot = liveVaultRoot,
                allowMissingSidecarsWhenCheckpointed = true
            )
            persistJournalTransition(RestoreJournalState.VERIFIED)
            commitVerified = true
            recoveryArtifactsRetained = false
        }

        internal fun markRecoveryArtifactsRetained() {
            if (rollbackSnapshotCreated && !commitVerified && !rollbackCompleted) {
                recoveryArtifactsRetained = true
            }
        }

        fun commitToLive(
            liveDbDir: File,
            liveVaultRoot: File,
            deferVerifiedState: Boolean = false,
            beforeTargetWriteHook: ((File) -> Unit)? = null
        ): Result<Unit> {
            return try {
                if (!liveDbDir.exists() && !liveDbDir.mkdirs()) {
                    return Result.failure(BackupRestoreError.CommitFailed("Failed to prepare live database directory."))
                }
                if (!liveVaultRoot.exists() && !liveVaultRoot.mkdirs()) {
                    return Result.failure(BackupRestoreError.CommitFailed("Failed to prepare live vault directory."))
                }
                symlinkChecker(liveDbDir, liveDbDir)
                symlinkChecker(liveVaultRoot, liveVaultRoot)
                if (liveDbDir.canonicalPath != journalRecord.liveDbDirPath ||
                    liveVaultRoot.canonicalPath != journalRecord.liveVaultRootPath
                ) {
                    return Result.failure(BackupRestoreError.UnsafeArchivePath("Live restore destination does not match staged recovery journal."))
                }

                // Re-verify all target boundaries before snapshotting or mutating live state
                for (entry in stagedFiles) {
                    val liveRoot = if (entry.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
                    boundaryValidator(liveRoot, entry.relativeSegments, false)
                }

                val existingLiveBytes = computeLiveRestoreTargetBytes(liveDbDir, liveVaultRoot)
                val stagedBytes = stagedFiles.sumOf { it.stagedFile.length() }
                storageChecker(stagingRoot, existingLiveBytes)
                storageChecker(liveVaultRoot, stagedBytes)

                // Phase 1: Snapshot current live database and vault state and persist verified manifest + ROLLBACK_READY
                val rollbackDbDir = File(rollbackRoot, "databases").apply {
                    if (!exists() && !mkdirs()) throw IOException("Failed to initialize database rollback directory")
                }
                val rollbackVaultDir = File(rollbackRoot, "vault").apply {
                    if (!exists() && !mkdirs()) throw IOException("Failed to initialize vault rollback directory")
                }
                symlinkChecker(rollbackRoot, rollbackDbDir)
                symlinkChecker(rollbackRoot, rollbackVaultDir)

                val rollbackManifest = mutableListOf<JournalFileEntry>()
                val hasMainDbSnapshot = snapshotDatabaseFiles(liveDbDir, rollbackDbDir, rollbackManifest)
                snapshotDirectory(liveVaultRoot, liveVaultRoot, rollbackVaultDir, emptyList(), rollbackManifest)
                verifySnapshotFilesAgainstManifest(rollbackDbDir, rollbackVaultDir, rollbackManifest)

                persistJournalTransition(
                    newState = RestoreJournalState.ROLLBACK_READY,
                    rollbackDatabasePresent = hasMainDbSnapshot,
                    rollbackEntries = rollbackManifest.toList()
                )
                rollbackSnapshotCreated = true

                // Re-verify rollback manifest readability/hashes & record COMMITTING before any live mutation
                verifySnapshotFilesAgainstManifest(rollbackDbDir, rollbackVaultDir, journalRecord.rollbackEntries)
                persistJournalTransition(RestoreJournalState.COMMITTING)

                // Phase 2: Clear previous database sidecars & old vault files, then copy & sync staged files
                try {
                    clearLiveDatabaseFiles(liveDbDir)
                    clearDirectoryChildren(liveVaultRoot)

                    for (entry in stagedFiles) {
                        val liveRoot = if (entry.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
                        val targetFile = boundaryValidator(liveRoot, entry.relativeSegments, false)
                        val parent = targetFile.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw IOException("Failed to prepare live restore directory.")
                        }
                        val verifiedTarget = boundaryValidator(liveRoot, entry.relativeSegments, false)
                        beforeTargetWriteHook?.invoke(verifiedTarget)
                        val (writtenBytes, writtenSha256) = copyFileAndSyncAndHash(entry.stagedFile, verifiedTarget)
                        if (writtenBytes != entry.sizeBytes || writtenSha256 != entry.sha256) {
                            throw BackupRestoreError.CommitFailed("Restored target integrity verification failed after write.")
                        }
                    }

                    // Ensure no orphaned WAL/SHM sidecar exists without its matching staged entry
                    val stagedDbNames = stagedFiles
                        .filter { it.category == RestoreDestinationCategory.DATABASE }
                        .map { it.relativeSegments.single() }
                        .toSet()
                    for (dbName in ALLOWED_DATABASE_FILES) {
                        if (dbName !in stagedDbNames && File(liveDbDir, dbName).exists()) {
                            throw BackupRestoreError.CommitFailed("Unexpected database sidecar remained after restore commit.")
                        }
                    }
                    verifyLiveTargetsMatchManifest(
                        entries = journalRecord.targetEntries,
                        liveDbDir = liveDbDir,
                        liveVaultRoot = liveVaultRoot,
                        allowMissingSidecarsWhenCheckpointed = false
                    )
                } catch (commitError: Exception) {
                    val rollbackResult = rollback(liveDbDir, liveVaultRoot)
                    if (rollbackResult.isFailure) {
                        recoveryArtifactsRetained = true
                        return Result.failure(
                            BackupRestoreError.CommitFailed(
                                "Restore commit failed and rollback could not restore all prior files; recovery artifacts retained.",
                                commitError
                            )
                        )
                    }
                    recoveryArtifactsRetained = false
                    return if (commitError is BackupRestoreError) {
                        Result.failure(commitError)
                    } else {
                        Result.failure(
                            BackupRestoreError.CommitFailed(
                                "Restore failed during live commit; previous vault state restored cleanly.",
                                commitError
                            )
                        )
                    }
                }

                commitFinishedSuccessfully = true
                if (!deferVerifiedState) {
                    persistJournalTransition(RestoreJournalState.VERIFIED)
                    commitVerified = true
                }
                Result.success(Unit)
            } catch (e: BackupRestoreError) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(BackupRestoreError.CommitFailed("Failed to finalize vault restoration.", e))
            }
        }

        internal fun rollback(liveDbDir: File, liveVaultRoot: File): Result<Unit> {
            if (!rollbackSnapshotCreated) {
                return Result.success(Unit)
            }
            return try {
                val rollbackDbDir = File(rollbackRoot, "databases")
                val rollbackVaultDir = File(rollbackRoot, "vault")

                persistJournalTransition(RestoreJournalState.RECOVERING)
                verifySnapshotFilesAgainstManifest(rollbackDbDir, rollbackVaultDir, journalRecord.rollbackEntries)

                if (!liveDbDir.exists() && !liveDbDir.mkdirs()) {
                    throw IOException("Unable to recreate live database directory during rollback.")
                }
                if (!liveVaultRoot.exists() && !liveVaultRoot.mkdirs()) {
                    throw IOException("Unable to recreate live vault directory during rollback.")
                }
                symlinkChecker(liveDbDir, liveDbDir)
                symlinkChecker(liveVaultRoot, liveVaultRoot)
                if (!liveDbDir.isDirectory || !liveVaultRoot.isDirectory) {
                    throw IOException("Live restore destination is not a directory during rollback.")
                }

                clearLiveDatabaseFiles(liveDbDir)
                clearDirectoryChildren(liveVaultRoot)

                for (entry in journalRecord.rollbackEntries) {
                    val segments = entry.relativeSegments()
                    val srcRoot = if (entry.category == RestoreDestinationCategory.DATABASE) rollbackDbDir else rollbackVaultDir
                    val dstRoot = if (entry.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
                    val srcFile = boundaryValidator(srcRoot, segments, false)
                    val dstFile = boundaryValidator(dstRoot, segments, false)
                    dstFile.parentFile?.let { parent ->
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw IOException("Failed to recreate directory during rollback.")
                        }
                    }
                    val verifiedDst = boundaryValidator(dstRoot, segments, false)
                    val (writtenBytes, writtenSha256) = copyFileAndSyncAndHash(srcFile, verifiedDst)
                    if (writtenBytes != entry.sizeBytes || writtenSha256 != entry.sha256) {
                        throw BackupRestoreError.CommitFailed("Rollback copy verification failed for ${entry.relativePath}.")
                    }
                }

                verifyLiveTargetsMatchManifest(
                    entries = journalRecord.rollbackEntries,
                    liveDbDir = liveDbDir,
                    liveVaultRoot = liveVaultRoot,
                    allowMissingSidecarsWhenCheckpointed = false
                )

                persistJournalTransition(RestoreJournalState.ROLLED_BACK)
                rollbackCompleted = true
                recoveryArtifactsRetained = false
                Result.success(Unit)
            } catch (e: Exception) {
                recoveryArtifactsRetained = true
                Result.failure(BackupRestoreError.CommitFailed("Rollback failed to restore prior vault state.", e))
            }
        }

        private fun computeLiveRestoreTargetBytes(liveDbDir: File, liveVaultRoot: File): Long {
            var total = 0L
            for (dbName in ALLOWED_DATABASE_FILES) {
                val f = File(liveDbDir, dbName)
                if (f.exists() && f.isFile) {
                    total += f.length()
                }
            }
            total += directoryFileBytes(liveVaultRoot)
            return total
        }

        private fun directoryFileBytes(dir: File): Long {
            if (!dir.exists() || isSymlinkChecker(dir)) return 0L
            val children = dir.listFiles() ?: return 0L
            var total = 0L
            for (child in children) {
                if (isSymlinkChecker(child)) continue
                total += if (child.isDirectory) directoryFileBytes(child) else child.length()
            }
            return total
        }

        private fun snapshotDatabaseFiles(
            liveDbDir: File,
            rollbackDbDir: File,
            rollbackManifest: MutableList<JournalFileEntry>
        ): Boolean {
            val mainDb = File(liveDbDir, "vault_metadata.db")
            if (!mainDb.exists()) {
                return false
            }
            for (dbName in ALLOWED_DATABASE_FILES) {
                val src = File(liveDbDir, dbName)
                if (src.exists()) {
                    symlinkChecker(liveDbDir, src)
                    if (!src.isFile) {
                        throw BackupRestoreError.ArchiveCollision("Expected live database file at ${src.name}.")
                    }
                    val dest = File(rollbackDbDir, dbName)
                    val (size, sha256) = copyFileAndSyncAndHash(src, dest)
                    rollbackManifest.add(
                        JournalFileEntry(
                            category = RestoreDestinationCategory.DATABASE,
                            relativePath = dbName,
                            sizeBytes = size,
                            sha256 = sha256
                        )
                    )
                }
            }
            return true
        }

        private fun snapshotDirectory(
            rootDir: File,
            currentDir: File,
            destDir: File,
            relSegments: List<String>,
            rollbackManifest: MutableList<JournalFileEntry>
        ) {
            if (!currentDir.exists()) return
            symlinkChecker(rootDir, currentDir)
            val children = currentDir.listFiles() ?: return
            for (child in children) {
                if (isSymlinkChecker(child)) {
                    throw BackupRestoreError.UnsafeArchivePath("Existing live vault contains a symbolic link.")
                }
                val childSegments = relSegments + child.name
                val destChild = File(destDir, child.name)
                if (child.isDirectory) {
                    if (!destChild.exists() && !destChild.mkdirs()) {
                        throw IOException("Failed to create rollback directory ${destChild.name}")
                    }
                    snapshotDirectory(rootDir, child, destChild, childSegments, rollbackManifest)
                } else if (child.isFile) {
                    destChild.parentFile?.mkdirs()
                    val (size, sha256) = copyFileAndSyncAndHash(child, destChild)
                    rollbackManifest.add(
                        JournalFileEntry(
                            category = RestoreDestinationCategory.VAULT,
                            relativePath = childSegments.joinToString("/"),
                            sizeBytes = size,
                            sha256 = sha256
                        )
                    )
                }
            }
        }

        private fun verifySnapshotFilesAgainstManifest(
            rollbackDbDir: File,
            rollbackVaultDir: File,
            manifest: List<JournalFileEntry>
        ) {
            for (entry in manifest) {
                val baseDir = if (entry.category == RestoreDestinationCategory.DATABASE) rollbackDbDir else rollbackVaultDir
                val file = boundaryValidator(baseDir, entry.relativeSegments(), false)
                if (!file.exists() || !file.isFile || isSymlinkChecker(file)) {
                    throw BackupRestoreError.CommitFailed("Rollback snapshot entry missing or invalid: ${entry.relativePath}")
                }
                val (actualSize, actualHash) = BackupRestoreJournal.sha256AndLength(file)
                if (actualSize != entry.sizeBytes || actualHash != entry.sha256) {
                    throw BackupRestoreError.CommitFailed("Rollback snapshot verification failed for ${entry.relativePath}")
                }
            }
        }

        private fun verifyLiveTargetsMatchManifest(
            entries: List<JournalFileEntry>,
            liveDbDir: File,
            liveVaultRoot: File,
            allowMissingSidecarsWhenCheckpointed: Boolean
        ) {
            for (entry in entries) {
                if (allowMissingSidecarsWhenCheckpointed && entry.category == RestoreDestinationCategory.DATABASE) {
                    if (entry.relativePath == "vault_metadata.db") {
                        val dbTarget = boundaryValidator(liveDbDir, entry.relativeSegments(), false)
                        if (!dbTarget.exists() || !dbTarget.isFile || isSymlinkChecker(dbTarget) || dbTarget.length() <= 0L) {
                            throw BackupRestoreError.CommitFailed("Restored database file is missing or empty.")
                        }
                    }
                    continue
                }
                val baseDir = if (entry.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
                val target = boundaryValidator(baseDir, entry.relativeSegments(), false)
                if (!target.exists() || !target.isFile || isSymlinkChecker(target)) {
                    throw BackupRestoreError.CommitFailed("Live restore verification failed: missing ${entry.relativePath}")
                }
                val (actualSize, actualHash) = BackupRestoreJournal.sha256AndLength(target)
                if (actualSize != entry.sizeBytes || actualHash != entry.sha256) {
                    throw BackupRestoreError.CommitFailed("Live target verification mismatch for ${entry.relativePath}")
                }
            }
        }

        private fun clearLiveDatabaseFiles(liveDbDir: File) {
            for (dbName in ALLOWED_DATABASE_FILES) {
                val target = File(liveDbDir, dbName)
                if (isSymlinkChecker(target)) {
                    if (!target.delete()) {
                        throw IOException("Failed to remove symbolic link in live database directory: ${target.name}")
                    }
                    continue
                }
                if (target.exists() && !target.delete()) {
                    throw IOException("Failed to clear previous database file ${target.name}")
                }
            }
        }

        private fun clearDirectoryChildren(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (isSymlinkChecker(child)) {
                    if (!child.delete()) {
                        throw IOException("Failed to remove symbolic link in live vault directory.")
                    }
                } else if (!child.deleteRecursively()) {
                    throw IOException("Failed to clear previous vault entry ${child.name}")
                }
            }
        }

        private fun copyFileAndSyncAndHash(source: File, destination: File): Pair<Long, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(COPY_BUFFER_SIZE)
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

        fun cleanup() {
            try {
                val shouldRetainRecovery = recoveryArtifactsRetained ||
                    (rollbackSnapshotCreated && !commitFinishedSuccessfully && !rollbackCompleted) ||
                    (commitFinishedSuccessfully && !commitVerified && !rollbackCompleted)
                if (shouldRetainRecovery && rollbackRoot.exists()) {
                    recoveryArtifactsRetained = true
                    stagingRoot.listFiles()?.forEach { child ->
                        if (child.name != rollbackRoot.name &&
                            child.name != BackupRestoreJournal.JOURNAL_FILE_NAME
                        ) {
                            child.deleteRecursively()
                        }
                    }
                } else {
                    stagingRoot.deleteRecursively()
                }
            } catch (_: Exception) {
                // Best-effort temporary cleanup
            }
        }
    }

    companion object {
        const val MAX_BACKUP_FILE_BYTES: Long = 512L * 1024L * 1024L
        const val MAX_ENTRY_COUNT: Int = 10_000
        const val MAX_ENTRY_UNCOMPRESSED_BYTES: Long = 512L * 1024L * 1024L
        const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 1024L * 1024L * 1024L
        const val MIN_STORAGE_HEADROOM_BYTES: Long = 16L * 1024L * 1024L

        internal const val COPY_BUFFER_SIZE = 8192
        private const val HEADER_SALT_BYTES = 16
        private const val HEADER_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        internal const val ENCRYPTED_ARCHIVE_OVERHEAD_BYTES: Long =
            (HEADER_SALT_BYTES + HEADER_IV_BYTES + GCM_TAG_BYTES).toLong()
        private const val MIN_ENCRYPTED_BYTES = HEADER_SALT_BYTES + HEADER_IV_BYTES + GCM_TAG_BYTES
        internal const val STAGING_PARENT_DIR = "restore_staging"
        internal const val EXPORT_STAGING_DIR = "backup_export_staging"

        internal fun resolveProtectedWorkspaceBase(context: Context): File {
            return context.noBackupFilesDir ?: context.filesDir
        }

        internal fun resolveRestoreStagingParent(context: Context): File {
            return File(resolveProtectedWorkspaceBase(context), STAGING_PARENT_DIR)
        }

        internal fun resolveExportStagingParent(context: Context): File {
            return File(resolveProtectedWorkspaceBase(context), EXPORT_STAGING_DIR)
        }

        internal val ALLOWED_DATABASE_FILES = setOf(
            "vault_metadata.db",
            "vault_metadata.db-wal",
            "vault_metadata.db-shm"
        )

        private fun resolveExistingStorageDir(dir: File): File {
            var current: File? = dir
            while (current != null && !current.exists()) {
                current = current.parentFile
            }
            return current ?: dir
        }

        internal fun defaultAvailableHeapBytes(): Long {
            val runtime = Runtime.getRuntime()
            val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            return (runtime.maxMemory() - used).coerceAtLeast(0L)
        }
    }

    internal fun computeLegacyDecryptBudgetBytes(): Long {
        // Legacy single-tag AES/GCM/NoPadding providers buffer ciphertext/plaintext internally
        // until doFinal() verifies the authentication tag. Enforce a conservative ceiling based on
        // current free heap so oversized encrypted archives fail safely before OOM.
        val heapBudget = (availableHeapProvider().toDouble() * 0.45).toLong().coerceAtLeast(0L)
        return minOf(maxBackupFileBytes, heapBudget)
    }

    internal fun ensureSufficientStorage(targetDir: File, requiredBytes: Long) {
        val needed = requiredBytes.coerceAtLeast(0L) + storageHeadroomBytes
        val usable = availableStorageProvider(targetDir)
        if (usable < needed) {
            throw BackupRestoreError.InsufficientStorage(
                "Insufficient available storage to complete backup operation safely."
            )
        }
    }

    fun checkExportResourceBudget(
        stagingDir: File,
        destinationDir: File,
        estimatedPayloadBytes: Long
    ): Result<Unit> {
        return try {
            if (estimatedPayloadBytes > maxTotalUncompressedBytes) {
                return Result.failure(
                    BackupRestoreError.ArchiveBoundsExceeded(
                        "Vault size exceeds supported backup archive limit."
                    )
                )
            }
            ensureSufficientStorage(stagingDir, estimatedPayloadBytes)
            ensureSufficientStorage(destinationDir, estimatedPayloadBytes)
            Result.success(Unit)
        } catch (e: BackupRestoreError) {
            Result.failure(e)
        }
    }

    internal fun checkArchiveSizeLimit(archiveBytes: Long): Result<Unit> {
        return if (archiveBytes > maxBackupFileBytes) {
            Result.failure(
                BackupRestoreError.ArchiveBoundsExceeded(
                    "Backup archive exceeds maximum supported size."
                )
            )
        } else {
            Result.success(Unit)
        }
    }

    internal fun checkLegacyDecryptBudget(archiveBytes: Long): Result<Unit> {
        val ciphertextBytes = (archiveBytes - (HEADER_SALT_BYTES + HEADER_IV_BYTES)).coerceAtLeast(0L)
        var legacyBudget = computeLegacyDecryptBudgetBytes()
        if (ciphertextBytes > legacyBudget) {
            Runtime.getRuntime().gc()
            legacyBudget = computeLegacyDecryptBudgetBytes()
        }
        return if (ciphertextBytes > legacyBudget) {
            Result.failure(
                BackupRestoreError.ArchiveBoundsExceeded(
                    "Encrypted backup exceeds available memory budget for single-tag AES-GCM decryption."
                )
            )
        } else {
            Result.success(Unit)
        }
    }

    fun prepareStagedRestore(
        backupFile: File,
        password: String,
        liveDbDir: File,
        liveVaultRoot: File
    ): Result<StagedRestore> {
        val protectedBase = resolveProtectedWorkspaceBase(context)
        val stagingParent = resolveRestoreStagingParent(context)
        val stagingRoot = File(stagingParent, "stage_${UUID.randomUUID()}")
        var stagedReady = false

        return try {
            if (!backupFile.exists() || !backupFile.isFile || !backupFile.canRead()) {
                return Result.failure(BackupRestoreError.InvalidBackupFile("Backup file is missing or unreadable."))
            }
            val fileLength = backupFile.length()
            if (fileLength <= 0L) {
                return Result.failure(BackupRestoreError.InvalidArchiveFormat("Backup file is empty."))
            }
            if (fileLength > maxBackupFileBytes) {
                return Result.failure(BackupRestoreError.ArchiveBoundsExceeded("Backup file exceeds maximum supported size."))
            }

            if (!stagingParent.exists() && !stagingParent.mkdirs()) {
                return Result.failure(BackupRestoreError.CommitFailed("Unable to initialize private staging area."))
            }
            ensureNoSymlinkAtOrBelow(protectedBase, stagingParent)

            if (!stagingRoot.mkdirs()) {
                return Result.failure(BackupRestoreError.CommitFailed("Unable to create unique staging directory."))
            }
            ensureNoSymlinkAtOrBelow(stagingParent, stagingRoot)

            val stagedZip = File(stagingRoot, "archive.zip")
            if (password.isNotEmpty()) {
                checkLegacyDecryptBudget(fileLength).getOrElse { err ->
                    return Result.failure(err)
                }
                ensureSufficientStorage(stagingRoot, fileLength)
                decryptBackupToFile(
                    backupFile = backupFile,
                    password = password,
                    stagedZip = stagedZip,
                    maxOutputBytes = maxTotalUncompressedBytes
                ).getOrElse { err ->
                    return Result.failure(
                        if (err is BackupRestoreError) err
                        else BackupRestoreError.DecryptionFailed(
                            "Failed to decrypt backup. Incorrect password or corrupted payload.",
                            err
                        )
                    )
                }
            } else {
                if (!hasZipMagicHeader(backupFile)) {
                    return Result.failure(BackupRestoreError.InvalidArchiveFormat("Backup file is not a valid ZIP archive."))
                }
                ensureSufficientStorage(stagingRoot, fileLength)
                copyPlaintextBackupToStagedZip(backupFile, stagedZip)
            }

            // Only verify ZIP magic after AEAD tag authentication has succeeded above
            if (!hasZipMagicHeader(stagedZip)) {
                return Result.failure(BackupRestoreError.InvalidArchiveFormat("Backup file is not a valid ZIP archive."))
            }

            val stagedDbRoot = File(stagingRoot, "databases").apply { if (!mkdirs()) throw IOException("Failed staging db root") }
            val stagedVaultRoot = File(stagingRoot, "vault").apply { if (!mkdirs()) throw IOException("Failed staging vault root") }
            ensureNoSymlinkAtOrBelow(stagingRoot, stagedDbRoot)
            ensureNoSymlinkAtOrBelow(stagingRoot, stagedVaultRoot)

            val stagedFiles = mutableListOf<StagedRestoreFile>()
            try {
                ZipFile(stagedZip).use { zipFile ->
                    val validatedEntries = validateZipDirectoryAndMetadata(zipFile)
                    val declaredBytes = validatedEntries
                        .filter { !it.isDirectory && it.zipEntry.size > 0L }
                        .sumOf { it.zipEntry.size }
                    ensureSufficientStorage(stagingRoot, declaredBytes)
                    extractValidatedEntries(
                        zipFile = zipFile,
                        entries = validatedEntries,
                        stagedDbRoot = stagedDbRoot,
                        stagedVaultRoot = stagedVaultRoot,
                        stagedFiles = stagedFiles
                    )
                }
            } finally {
                stagedZip.delete()
            }

            // Verify live destination containment, symlinks, file-vs-directory collisions,
            // and destination storage BEFORE closing Room or mutating live vault files.
            var totalStagedBytes = 0L
            for (staged in stagedFiles) {
                val liveRoot = if (staged.category == RestoreDestinationCategory.DATABASE) liveDbDir else liveVaultRoot
                resolveContainedTarget(liveRoot, staged.relativeSegments, isDirectory = false)
                totalStagedBytes += staged.stagedFile.length()
            }
            ensureSufficientStorage(liveDbDir, totalStagedBytes)
            ensureSufficientStorage(liveVaultRoot, totalStagedBytes)

            val now = System.currentTimeMillis()
            val targetManifest = stagedFiles.map { staged ->
                JournalFileEntry(
                    category = staged.category,
                    relativePath = staged.relativeSegments.joinToString("/"),
                    sizeBytes = staged.sizeBytes,
                    sha256 = staged.sha256
                )
            }
            val initialJournal = RestoreJournalRecord(
                operationId = stagingRoot.name,
                state = RestoreJournalState.STAGED,
                liveDbDirPath = liveDbDir.canonicalPath,
                liveVaultRootPath = liveVaultRoot.canonicalPath,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
                rollbackDatabasePresent = false,
                rollbackEntries = emptyList(),
                targetEntries = targetManifest
            )
            BackupRestoreJournal.writeAtomic(stagingRoot, initialJournal)

            stagedReady = true
            Result.success(
                StagedRestore(
                    stagingRoot = stagingRoot,
                    stagedFiles = stagedFiles.toList(),
                    journalRecord = initialJournal,
                    boundaryValidator = { root, segments, isDir -> resolveContainedTarget(root, segments, isDir) },
                    symlinkChecker = { base, target -> ensureNoSymlinkAtOrBelow(base, target) },
                    isSymlinkChecker = { file -> isSymbolicLink(file) },
                    storageChecker = { dir, bytes -> ensureSufficientStorage(dir, bytes) }
                )
            )
        } catch (e: BackupRestoreError) {
            Result.failure(e)
        } catch (e: java.util.zip.ZipException) {
            Result.failure(BackupRestoreError.InvalidArchiveFormat("Backup archive is malformed or corrupted.", e))
        } catch (e: Exception) {
            Result.failure(BackupRestoreError.InvalidArchiveFormat("Failed to validate backup archive.", e))
        } finally {
            if (!stagedReady) {
                try {
                    stagingRoot.deleteRecursively()
                } catch (_: Exception) {
                    // Best-effort cleanup
                }
            }
        }
    }

    private fun copyPlaintextBackupToStagedZip(source: File, stagedZip: File) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var totalCopied = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(stagedZip).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    totalCopied += read
                    if (totalCopied > maxBackupFileBytes) {
                        throw BackupRestoreError.ArchiveBoundsExceeded("Backup file exceeds maximum supported size.")
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    private fun validateZipDirectoryAndMetadata(zipFile: ZipFile): List<ValidatedArchiveEntry> {
        val entries = mutableListOf<ValidatedArchiveEntry>()
        val seenExactFileKeys = HashSet<String>()
        val seenFoldedFileKeys = HashSet<String>()
        val seenDirectoryKeys = HashSet<String>()
        val seenFoldedDirectoryKeys = HashSet<String>()

        val enumeration = zipFile.entries()
        while (enumeration.hasMoreElements()) {
            val zipEntry = enumeration.nextElement()
            if (entries.size >= maxEntryCount) {
                throw BackupRestoreError.ArchiveBoundsExceeded("Backup archive exceeds maximum entry count.")
            }

            val validated = parseAndClassifyEntry(zipEntry)
            if (!validated.isDirectory && zipEntry.size > maxEntryUncompressedBytes) {
                throw BackupRestoreError.ArchiveBoundsExceeded("Backup archive contains an oversized entry.")
            }

            val categoryPrefix = if (validated.category == RestoreDestinationCategory.DATABASE) "databases" else "vault"
            if (validated.isDirectory) {
                registerDirectoryHierarchy(
                    categoryPrefix,
                    validated.relativeSegments,
                    seenDirectoryKeys,
                    seenFoldedDirectoryKeys
                )
            } else {
                val relPath = validated.relativeSegments.joinToString("/")
                val exactKey = "$categoryPrefix/$relPath"
                val foldedKey = exactKey.lowercase(Locale.ROOT)
                if (!seenExactFileKeys.add(exactKey)) {
                    throw BackupRestoreError.ArchiveCollision("Backup archive contains duplicate entry paths.")
                }
                if (!seenFoldedFileKeys.add(foldedKey)) {
                    throw BackupRestoreError.ArchiveCollision("Backup archive contains conflicting entry names.")
                }
                if (validated.relativeSegments.size > 1) {
                    registerDirectoryHierarchy(
                        categoryPrefix,
                        validated.relativeSegments.dropLast(1),
                        seenDirectoryKeys,
                        seenFoldedDirectoryKeys
                    )
                } else {
                    seenDirectoryKeys.add(categoryPrefix)
                    seenFoldedDirectoryKeys.add(categoryPrefix.lowercase(Locale.ROOT))
                }
            }
            entries.add(validated)
        }

        for (fileKey in seenExactFileKeys) {
            if (fileKey in seenDirectoryKeys) {
                throw BackupRestoreError.ArchiveCollision("Backup archive contains conflicting file and directory paths.")
            }
        }
        for (foldedFileKey in seenFoldedFileKeys) {
            if (foldedFileKey in seenFoldedDirectoryKeys) {
                throw BackupRestoreError.ArchiveCollision("Backup archive contains conflicting file and directory paths.")
            }
        }

        if (seenExactFileKeys.isEmpty()) {
            throw BackupRestoreError.InvalidArchiveFormat("Backup archive contains no restorable files.")
        }

        val hasDbSidecars = ("databases/vault_metadata.db-wal" in seenExactFileKeys) ||
            ("databases/vault_metadata.db-shm" in seenExactFileKeys)
        if (hasDbSidecars && "databases/vault_metadata.db" !in seenExactFileKeys) {
            throw BackupRestoreError.InvalidArchiveFormat(
                "Backup archive contains database WAL/SHM sidecar without main database file."
            )
        }

        return entries
    }

    private fun registerDirectoryHierarchy(
        categoryPrefix: String,
        segments: List<String>,
        seenDirectoryKeys: MutableSet<String>,
        seenFoldedDirectoryKeys: MutableSet<String>
    ) {
        seenDirectoryKeys.add(categoryPrefix)
        seenFoldedDirectoryKeys.add(categoryPrefix.lowercase(Locale.ROOT))
        val builder = StringBuilder(categoryPrefix)
        for (segment in segments) {
            builder.append('/').append(segment)
            val key = builder.toString()
            seenDirectoryKeys.add(key)
            seenFoldedDirectoryKeys.add(key.lowercase(Locale.ROOT))
        }
    }

    private fun parseAndClassifyEntry(zipEntry: ZipEntry): ValidatedArchiveEntry {
        val rawName = zipEntry.name
        if (rawName.isBlank()) {
            throw BackupRestoreError.UnsafeArchivePath("Backup archive contains an empty entry name.")
        }
        if (rawName.indexOf('\u0000') >= 0 || rawName.indexOf('\\') >= 0 || rawName.indexOf('\r') >= 0 || rawName.indexOf('\n') >= 0) {
            throw BackupRestoreError.UnsafeArchivePath("Backup archive contains disallowed path characters.")
        }
        if (rawName.startsWith("/")) {
            throw BackupRestoreError.UnsafeArchivePath("Backup archive contains an absolute path entry.")
        }
        if (rawName.length >= 2 && rawName[1] == ':' && rawName[0].isLetter()) {
            throw BackupRestoreError.UnsafeArchivePath("Backup archive contains a drive-prefixed path entry.")
        }
        if (!zipEntry.isDirectory && rawName.endsWith("/")) {
            throw BackupRestoreError.InvalidArchiveFormat("Backup archive contains a malformed file entry name.")
        }

        val normalized = if (zipEntry.isDirectory) rawName.removeSuffix("/") else rawName
        val segments = normalized.split('/')
        for (segment in segments) {
            if (segment.isEmpty()) {
                throw BackupRestoreError.UnsafeArchivePath("Backup archive contains empty path segments.")
            }
            if (segment == "." || segment == "..") {
                throw BackupRestoreError.UnsafeArchivePath("Backup archive contains relative traversal segments.")
            }
            if (segment.any { it.code < 0x20 }) {
                throw BackupRestoreError.UnsafeArchivePath("Backup archive contains control characters in entry name.")
            }
        }

        return when (segments[0]) {
            "databases" -> {
                val rel = segments.drop(1)
                if (zipEntry.isDirectory) {
                    if (rel.isNotEmpty()) {
                        throw BackupRestoreError.UnsafeArchivePath("Backup archive contains unsupported nested directory under databases.")
                    }
                    ValidatedArchiveEntry(zipEntry, RestoreDestinationCategory.DATABASE, emptyList(), isDirectory = true)
                } else {
                    if (rel.size != 1 || rel[0] !in ALLOWED_DATABASE_FILES) {
                        throw BackupRestoreError.UnsafeArchivePath("Backup archive contains an unsupported database entry.")
                    }
                    ValidatedArchiveEntry(zipEntry, RestoreDestinationCategory.DATABASE, rel, isDirectory = false)
                }
            }
            "vault" -> {
                val rel = segments.drop(1)
                if (!zipEntry.isDirectory && rel.isEmpty()) {
                    throw BackupRestoreError.UnsafeArchivePath("Backup archive contains an invalid vault file path.")
                }
                ValidatedArchiveEntry(zipEntry, RestoreDestinationCategory.VAULT, rel, isDirectory = zipEntry.isDirectory)
            }
            else -> {
                throw BackupRestoreError.UnsafeArchivePath("Backup archive contains an unsupported destination category.")
            }
        }
    }

    private fun extractValidatedEntries(
        zipFile: ZipFile,
        entries: List<ValidatedArchiveEntry>,
        stagedDbRoot: File,
        stagedVaultRoot: File,
        stagedFiles: MutableList<StagedRestoreFile>
    ) {
        var totalExtractedBytes = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)

        for (entry in entries) {
            val categoryRoot = if (entry.category == RestoreDestinationCategory.DATABASE) stagedDbRoot else stagedVaultRoot
            val stagedTarget = resolveContainedTarget(categoryRoot, entry.relativeSegments, entry.isDirectory)

            if (entry.isDirectory) {
                if (!stagedTarget.exists() && !stagedTarget.mkdirs()) {
                    throw BackupRestoreError.CommitFailed("Failed to create staged directory.")
                }
                ensureNoSymlinkAtOrBelow(categoryRoot, stagedTarget)
                continue
            }

            val parent = stagedTarget.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw BackupRestoreError.CommitFailed("Failed to prepare staged entry directory.")
            }
            val verifiedTarget = resolveContainedTarget(categoryRoot, entry.relativeSegments, isDirectory = false)

            var entryBytes = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            zipFile.getInputStream(entry.zipEntry).use { input ->
                FileOutputStream(verifiedTarget).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        entryBytes += read
                        totalExtractedBytes += read
                        if (entryBytes > maxEntryUncompressedBytes || totalExtractedBytes > maxTotalUncompressedBytes) {
                            throw BackupRestoreError.ArchiveBoundsExceeded("Backup archive exceeds permitted extraction size limits.")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }

            stagedFiles.add(
                StagedRestoreFile(
                    category = entry.category,
                    relativeSegments = entry.relativeSegments,
                    stagedFile = verifiedTarget,
                    sizeBytes = entryBytes,
                    sha256 = sha256Hex
                )
            )
        }
    }

    internal fun resolveContainedTarget(
        categoryRoot: File,
        relativeSegments: List<String>,
        isDirectory: Boolean
    ): File {
        ensureNoSymlinkAtOrBelow(categoryRoot, categoryRoot)
        if (categoryRoot.exists() && !categoryRoot.isDirectory) {
            throw BackupRestoreError.ArchiveCollision("Destination root is not a directory.")
        }

        var current = categoryRoot
        for ((index, segment) in relativeSegments.withIndex()) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw BackupRestoreError.UnsafeArchivePath("Backup archive contains unsafe path segment.")
            }
            current = File(current, segment)
            ensureNoSymlinkAtOrBelow(categoryRoot, current)
            val isIntermediate = index < relativeSegments.lastIndex
            if (isIntermediate && current.exists() && !current.isDirectory) {
                throw BackupRestoreError.ArchiveCollision("Path traverses an existing non-directory file.")
            }
        }

        val canonicalRoot = categoryRoot.canonicalFile
        val canonicalTarget = current.canonicalFile
        val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) {
            canonicalRoot.path
        } else {
            canonicalRoot.path + File.separator
        }

        if (relativeSegments.isEmpty()) {
            if (canonicalTarget.path != canonicalRoot.path) {
                throw BackupRestoreError.UnsafeArchivePath("Resolved root directory escapes permitted boundary.")
            }
        } else {
            if (!canonicalTarget.path.startsWith(rootPrefix)) {
                throw BackupRestoreError.UnsafeArchivePath("Resolved entry escapes permitted directory boundary.")
            }
        }

        if (!isDirectory && current.exists() && current.isDirectory) {
            throw BackupRestoreError.ArchiveCollision("Target file path conflicts with an existing directory.")
        }
        if (isDirectory && current.exists() && !current.isDirectory) {
            throw BackupRestoreError.ArchiveCollision("Target directory path conflicts with an existing file.")
        }

        return current
    }

    private fun ensureNoSymlinkAtOrBelow(baseDir: File, targetFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26SymlinkChecker.ensureNoSymlinks(baseDir, targetFile)
        }
    }

    private fun isSymbolicLink(file: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26SymlinkChecker.isSymbolicLink(file)
        } else {
            false
        }
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 4L) return false
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < 4) {
                val read = input.read(header, offset, 4 - offset)
                if (read == -1) return false
                offset += read
            }
        }
        if (header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) return false
        return (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
            (header[2] == 0x05.toByte() && header[3] == 0x06.toByte())
    }

    private fun decryptBackupToFile(
        backupFile: File,
        password: String,
        stagedZip: File,
        maxOutputBytes: Long
    ): Result<Unit> {
        if (backupFile.length() < MIN_ENCRYPTED_BYTES) {
            return Result.failure(BackupRestoreError.DecryptionFailed("Encrypted backup payload is too short."))
        }

        val salt = ByteArray(HEADER_SALT_BYTES)
        val iv = ByteArray(HEADER_IV_BYTES)
        FileInputStream(backupFile).use { input ->
            readExactBytes(input, salt)
            readExactBytes(input, iv)
        }

        return try {
            try {
                decryptStreamWithIterations(
                    backupFile = backupFile,
                    password = password,
                    salt = salt,
                    iv = iv,
                    iterations = 100_000,
                    stagedZip = stagedZip,
                    maxOutputBytes = maxOutputBytes
                )
            } catch (primaryErr: GeneralSecurityException) {
                stagedZip.delete()
                try {
                    decryptStreamWithIterations(
                        backupFile = backupFile,
                        password = password,
                        salt = salt,
                        iv = iv,
                        iterations = 10_000,
                        stagedZip = stagedZip,
                        maxOutputBytes = maxOutputBytes
                    )
                } catch (fallbackErr: GeneralSecurityException) {
                    stagedZip.delete()
                    Result.failure(
                        BackupRestoreError.DecryptionFailed(
                            "Failed to decrypt backup. Incorrect password or corrupted payload.",
                            fallbackErr
                        )
                    )
                }
            }
        } catch (e: BackupRestoreError) {
            stagedZip.delete()
            Result.failure(e)
        } catch (e: Exception) {
            stagedZip.delete()
            Result.failure(
                BackupRestoreError.DecryptionFailed(
                    "Failed to decrypt backup. Incorrect password or corrupted payload.",
                    e
                )
            )
        } finally {
            salt.fill(0)
            iv.fill(0)
        }
    }

    private fun decryptStreamWithIterations(
        backupFile: File,
        password: String,
        salt: ByteArray,
        iv: ByteArray,
        iterations: Int,
        stagedZip: File,
        maxOutputBytes: Long
    ): Result<Unit> {
        val passwordChars = password.toCharArray()
        var keyBytes: ByteArray? = null
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passwordChars, salt, iterations, 256)
        try {
            val tmp = factory.generateSecret(spec)
            keyBytes = tmp.encoded
            val secretKey = SecretKeySpec(keyBytes, "AES")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))

            val readBuffer = ByteArray(COPY_BUFFER_SIZE)
            var totalDecrypted = 0L

            FileInputStream(backupFile).use { input ->
                val headerDiscard = ByteArray(HEADER_SALT_BYTES + HEADER_IV_BYTES)
                readExactBytes(input, headerDiscard)

                FileOutputStream(stagedZip).use { output ->
                    while (true) {
                        val read = input.read(readBuffer)
                        if (read == -1) break
                        val chunk = cipher.update(readBuffer, 0, read)
                        if (chunk != null && chunk.isNotEmpty()) {
                            totalDecrypted += chunk.size
                            if (totalDecrypted > maxOutputBytes) {
                                chunk.fill(0)
                                throw BackupRestoreError.ArchiveBoundsExceeded("Decrypted backup exceeds supported size limit.")
                            }
                            output.write(chunk)
                            chunk.fill(0)
                        }
                    }
                    // Finalize and authenticate GCM tag before output is accepted
                    val finalChunk = cipher.doFinal()
                    if (finalChunk != null && finalChunk.isNotEmpty()) {
                        totalDecrypted += finalChunk.size
                        if (totalDecrypted > maxOutputBytes) {
                            finalChunk.fill(0)
                            throw BackupRestoreError.ArchiveBoundsExceeded("Decrypted backup exceeds supported size limit.")
                        }
                        output.write(finalChunk)
                        finalChunk.fill(0)
                    }
                    output.flush()
                }
            }
            return Result.success(Unit)
        } finally {
            passwordChars.fill('\u0000')
            spec.clearPassword()
            keyBytes?.fill(0)
        }
    }

    private fun readExactBytes(input: FileInputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val read = input.read(dest, offset, dest.size - offset)
            if (read == -1) {
                throw BackupRestoreError.DecryptionFailed("Encrypted backup header is incomplete.")
            }
            offset += read
        }
    }
}

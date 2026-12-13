package com.example.ui.settings

import android.os.Build
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale

internal enum class RestoreJournalState(val isTerminal: Boolean, val requiresRollbackOnStartup: Boolean) {
    STAGED(isTerminal = false, requiresRollbackOnStartup = false),
    ROLLBACK_READY(isTerminal = false, requiresRollbackOnStartup = false),
    COMMITTING(isTerminal = false, requiresRollbackOnStartup = true),
    RECOVERING(isTerminal = false, requiresRollbackOnStartup = true),
    VERIFIED(isTerminal = true, requiresRollbackOnStartup = false),
    ROLLED_BACK(isTerminal = true, requiresRollbackOnStartup = false)
}

internal data class JournalFileEntry(
    val category: RestoreDestinationCategory,
    val relativePath: String,
    val sizeBytes: Long,
    val sha256: String
) {
    fun relativeSegments(): List<String> = relativePath.split('/')
}

internal data class RestoreJournalRecord(
    val version: Int = BackupRestoreJournal.CURRENT_JOURNAL_VERSION,
    val operationId: String,
    val state: RestoreJournalState,
    val liveDbDirPath: String,
    val liveVaultRootPath: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val rollbackDatabasePresent: Boolean,
    val rollbackEntries: List<JournalFileEntry>,
    val targetEntries: List<JournalFileEntry>
)

internal object BackupRestoreJournal {
    const val CURRENT_JOURNAL_VERSION = 1
    const val JOURNAL_FILE_NAME = "restore_journal.json"
    const val JOURNAL_TEMP_FILE_NAME = "restore_journal.json.tmp"
    private const val JOURNAL_PREV_FILE_NAME = "restore_journal.json.prev"
    private const val MAX_JOURNAL_FILE_BYTES = 16L * 1024L * 1024L
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26AtomicJournalIO {
        fun isSymlink(file: File): Boolean {
            val path = file.toPath()
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)
        }

        fun atomicReplace(tempFile: File, targetFile: File, parentDir: File) {
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            runCatching {
                FileChannel.open(parentDir.toPath(), StandardOpenOption.READ).use { channel ->
                    channel.force(true)
                }
            }
        }
    }

    fun writeAtomic(stageDir: File, record: RestoreJournalRecord) {
        if (!stageDir.exists() && !stageDir.mkdirs()) {
            throw BackupRestoreError.CommitFailed("Failed to initialize restore journal directory.")
        }
        if (isSymbolicLink(stageDir)) {
            throw BackupRestoreError.UnsafeArchivePath("Restore journal directory cannot be a symbolic link.")
        }
        if (record.version != CURRENT_JOURNAL_VERSION) {
            throw BackupRestoreError.CommitFailed("Unsupported recovery journal version: ${record.version}.")
        }
        validateRecordFields(record, expectedOperationId = stageDir.name)

        val sortedRollback = record.rollbackEntries.sortedWith(compareBy({ it.category.name }, { it.relativePath }))
        val sortedTargets = record.targetEntries.sortedWith(compareBy({ it.category.name }, { it.relativePath }))
        val canonicalRecord = record.copy(
            rollbackEntries = sortedRollback,
            targetEntries = sortedTargets
        )
        val bodyDigest = computeCanonicalBodySha256(canonicalRecord)
        val rootJson = serializeToJson(canonicalRecord, bodyDigest)
        val serializedBytes = rootJson.toString(2).toByteArray(StandardCharsets.UTF_8)

        val tempFile = File(stageDir, JOURNAL_TEMP_FILE_NAME)
        val targetFile = File(stageDir, JOURNAL_FILE_NAME)
        if (isSymbolicLink(tempFile) || isSymbolicLink(targetFile)) {
            throw BackupRestoreError.UnsafeArchivePath("Recovery journal target cannot be a symbolic link.")
        }

        try {
            FileOutputStream(tempFile).use { out ->
                out.write(serializedBytes)
                out.flush()
                out.fd.sync()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Api26AtomicJournalIO.atomicReplace(tempFile, targetFile, stageDir)
            } else {
                replaceFileLegacy(tempFile, targetFile, File(stageDir, JOURNAL_PREV_FILE_NAME))
            }
        } catch (e: BackupRestoreError) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            throw BackupRestoreError.CommitFailed("Failed to persist durable restore recovery journal.", e)
        }
    }

    fun readAndVerify(journalFile: File, expectedOperationId: String): RestoreJournalRecord {
        if (!journalFile.exists() || !journalFile.isFile || !journalFile.canRead()) {
            throw BackupRestoreError.CommitFailed("Recovery journal is missing or unreadable.")
        }
        if (isSymbolicLink(journalFile)) {
            throw BackupRestoreError.UnsafeArchivePath("Recovery journal cannot be a symbolic link.")
        }
        val length = journalFile.length()
        if (length <= 0L || length > MAX_JOURNAL_FILE_BYTES) {
            throw BackupRestoreError.CommitFailed("Recovery journal size is invalid or bounded out of range.")
        }

        val rawText = try {
            journalFile.readText(StandardCharsets.UTF_8)
        } catch (e: Exception) {
            throw BackupRestoreError.CommitFailed("Failed to read recovery journal.", e)
        }

        val json = try {
            JSONObject(rawText)
        } catch (e: Exception) {
            throw BackupRestoreError.CommitFailed("Recovery journal is malformed JSON.", e)
        }

        val version = json.optInt("version", -1)
        if (!json.has("version") || json.opt("version") !is Number || version != CURRENT_JOURNAL_VERSION) {
            throw BackupRestoreError.CommitFailed("Unsupported or unknown recovery journal version: $version.")
        }

        val operationId = json.optString("operationId", "")
        if (operationId.isBlank() || operationId != expectedOperationId) {
            throw BackupRestoreError.CommitFailed("Recovery journal operation identifier mismatch.")
        }

        val stateName = json.optString("state", "")
        val state = RestoreJournalState.entries.firstOrNull { it.name == stateName }
            ?: throw BackupRestoreError.CommitFailed("Unknown recovery journal state: '$stateName'.")

        val liveDbDirPath = json.optString("liveDbDirPath", "")
        val liveVaultRootPath = json.optString("liveVaultRootPath", "")
        if (liveDbDirPath.isBlank() || liveVaultRootPath.isBlank()) {
            throw BackupRestoreError.CommitFailed("Recovery journal is missing live target paths.")
        }

        if (!json.has("createdAtEpochMs") || json.opt("createdAtEpochMs") !is Number ||
            !json.has("updatedAtEpochMs") || json.opt("updatedAtEpochMs") !is Number
        ) {
            throw BackupRestoreError.CommitFailed("Recovery journal is missing valid timestamps.")
        }
        val createdAtEpochMs = json.getLong("createdAtEpochMs")
        val updatedAtEpochMs = json.getLong("updatedAtEpochMs")
        if (createdAtEpochMs <= 0L || updatedAtEpochMs < createdAtEpochMs) {
            throw BackupRestoreError.CommitFailed("Recovery journal timestamps are invalid.")
        }

        if (!json.has("rollbackDatabasePresent") || json.opt("rollbackDatabasePresent") !is Boolean) {
            throw BackupRestoreError.CommitFailed("Recovery journal is missing database snapshot marker.")
        }
        val rollbackDatabasePresent = json.getBoolean("rollbackDatabasePresent")

        val rollbackArray = json.optJSONArray("rollbackEntries")
            ?: throw BackupRestoreError.CommitFailed("Recovery journal is missing rollback manifest.")
        val targetArray = json.optJSONArray("targetEntries")
            ?: throw BackupRestoreError.CommitFailed("Recovery journal is missing target manifest.")

        val rollbackEntries = parseEntriesArray(rollbackArray)
            .sortedWith(compareBy({ it.category.name }, { it.relativePath }))
        val targetEntries = parseEntriesArray(targetArray)
            .sortedWith(compareBy({ it.category.name }, { it.relativePath }))

        val bodySha256 = json.optString("bodySha256", "").lowercase(Locale.ROOT)
        if (!SHA256_REGEX.matches(bodySha256)) {
            throw BackupRestoreError.CommitFailed("Recovery journal checksum format is invalid.")
        }

        val parsedRecord = RestoreJournalRecord(
            version = version,
            operationId = operationId,
            state = state,
            liveDbDirPath = liveDbDirPath,
            liveVaultRootPath = liveVaultRootPath,
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
            rollbackDatabasePresent = rollbackDatabasePresent,
            rollbackEntries = rollbackEntries,
            targetEntries = targetEntries
        )
        validateRecordFields(parsedRecord, expectedOperationId = expectedOperationId)

        val expectedDigestBytes = computeCanonicalBodySha256(parsedRecord).toByteArray(StandardCharsets.US_ASCII)
        val actualDigestBytes = bodySha256.toByteArray(StandardCharsets.US_ASCII)
        if (!MessageDigest.isEqual(expectedDigestBytes, actualDigestBytes)) {
            throw BackupRestoreError.CommitFailed("Recovery journal checksum verification failed.")
        }

        return parsedRecord
    }

    fun sha256AndLength(file: File): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BackupRestoreManager.COPY_BUFFER_SIZE)
        var totalBytes = 0L
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                totalBytes += read
                digest.update(buffer, 0, read)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return totalBytes to hex
    }

    fun validateRelativeEntryPath(category: RestoreDestinationCategory, relativePath: String): List<String> {
        if (relativePath.isBlank() ||
            relativePath.indexOf('\u0000') >= 0 ||
            relativePath.indexOf('\\') >= 0 ||
            relativePath.indexOf('\r') >= 0 ||
            relativePath.indexOf('\n') >= 0 ||
            relativePath.startsWith("/") ||
            relativePath.endsWith("/")
        ) {
            throw BackupRestoreError.UnsafeArchivePath("Recovery manifest contains invalid relative path.")
        }
        val segments = relativePath.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == ".." || segment.any { it.code < 0x20 }) {
                throw BackupRestoreError.UnsafeArchivePath("Recovery manifest contains unsafe path segments.")
            }
        }
        if (category == RestoreDestinationCategory.DATABASE) {
            if (segments.size != 1 || segments[0] !in BackupRestoreManager.ALLOWED_DATABASE_FILES) {
                throw BackupRestoreError.UnsafeArchivePath("Recovery manifest contains unsupported database entry.")
            }
        }
        return segments
    }

    private fun parseEntriesArray(array: JSONArray): List<JournalFileEntry> {
        val list = ArrayList<JournalFileEntry>(array.length())
        val seenKeys = HashSet<String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)
                ?: throw BackupRestoreError.CommitFailed("Recovery manifest entry at index $i is invalid.")
            val categoryStr = item.optString("category", "")
            val category = RestoreDestinationCategory.entries.firstOrNull { it.name == categoryStr }
                ?: throw BackupRestoreError.CommitFailed("Recovery manifest entry has unknown category '$categoryStr'.")
            val relativePath = item.optString("relativePath", "")
            validateRelativeEntryPath(category, relativePath)

            if (!item.has("sizeBytes") || item.opt("sizeBytes") !is Number) {
                throw BackupRestoreError.CommitFailed("Recovery manifest entry missing byte length.")
            }
            val sizeBytes = item.getLong("sizeBytes")
            if (sizeBytes < 0L) {
                throw BackupRestoreError.CommitFailed("Recovery manifest entry has negative size.")
            }

            val sha256 = item.optString("sha256", "").lowercase(Locale.ROOT)
            if (!SHA256_REGEX.matches(sha256)) {
                throw BackupRestoreError.CommitFailed("Recovery manifest entry has invalid SHA-256 digest.")
            }

            val dedupKey = "${category.name}:$relativePath"
            if (!seenKeys.add(dedupKey)) {
                throw BackupRestoreError.CommitFailed("Recovery manifest contains duplicate path '$relativePath'.")
            }

            list.add(
                JournalFileEntry(
                    category = category,
                    relativePath = relativePath,
                    sizeBytes = sizeBytes,
                    sha256 = sha256
                )
            )
        }
        return list
    }

    private fun validateRecordFields(record: RestoreJournalRecord, expectedOperationId: String) {
        if (record.operationId.isBlank() || record.operationId != expectedOperationId) {
            throw BackupRestoreError.CommitFailed("Invalid recovery operation ID.")
        }
        if (record.liveDbDirPath.isBlank() || record.liveVaultRootPath.isBlank()) {
            throw BackupRestoreError.CommitFailed("Recovery journal target paths cannot be blank.")
        }
        val rollbackDbNames = record.rollbackEntries
            .filter { it.category == RestoreDestinationCategory.DATABASE }
            .map { it.relativePath }
            .toSet()
        val rollbackHasSidecars = rollbackDbNames.any { it != "vault_metadata.db" }
        val rollbackHasMainDb = "vault_metadata.db" in rollbackDbNames
        if (rollbackHasSidecars && !rollbackHasMainDb) {
            throw BackupRestoreError.CommitFailed("Rollback manifest contains WAL/SHM sidecar without main database.")
        }
        if (record.state != RestoreJournalState.STAGED && record.rollbackDatabasePresent != rollbackHasMainDb) {
            throw BackupRestoreError.CommitFailed("Rollback manifest database marker conflicts with manifest entries.")
        }
    }

    private fun serializeToJson(record: RestoreJournalRecord, bodySha256: String): JSONObject {
        return JSONObject().apply {
            put("version", record.version)
            put("operationId", record.operationId)
            put("state", record.state.name)
            put("liveDbDirPath", record.liveDbDirPath)
            put("liveVaultRootPath", record.liveVaultRootPath)
            put("createdAtEpochMs", record.createdAtEpochMs)
            put("updatedAtEpochMs", record.updatedAtEpochMs)
            put("rollbackDatabasePresent", record.rollbackDatabasePresent)
            put("rollbackEntries", entriesToJsonArray(record.rollbackEntries))
            put("targetEntries", entriesToJsonArray(record.targetEntries))
            put("bodySha256", bodySha256)
        }
    }

    private fun entriesToJsonArray(entries: List<JournalFileEntry>): JSONArray {
        return JSONArray().apply {
            entries.forEach { entry ->
                put(
                    JSONObject().apply {
                        put("category", entry.category.name)
                        put("relativePath", entry.relativePath)
                        put("sizeBytes", entry.sizeBytes)
                        put("sha256", entry.sha256)
                    }
                )
            }
        }
    }

    private fun computeCanonicalBodySha256(record: RestoreJournalRecord): String {
        val sb = StringBuilder(512)
        fun appendField(label: String, value: String) {
            sb.append(label).append('=').append(value.length).append(':').append(value).append('\n')
        }
        appendField("version", record.version.toString())
        appendField("operationId", record.operationId)
        appendField("state", record.state.name)
        appendField("liveDbDirPath", record.liveDbDirPath)
        appendField("liveVaultRootPath", record.liveVaultRootPath)
        appendField("createdAtEpochMs", record.createdAtEpochMs.toString())
        appendField("updatedAtEpochMs", record.updatedAtEpochMs.toString())
        appendField("rollbackDatabasePresent", record.rollbackDatabasePresent.toString())
        appendField("rollbackCount", record.rollbackEntries.size.toString())
        record.rollbackEntries.forEachIndexed { idx, entry ->
            appendField("rb[$idx]", "${entry.category.name}|${entry.relativePath}|${entry.sizeBytes}|${entry.sha256}")
        }
        appendField("targetCount", record.targetEntries.size.toString())
        record.targetEntries.forEachIndexed { idx, entry ->
            appendField("tg[$idx]", "${entry.category.name}|${entry.relativePath}|${entry.sizeBytes}|${entry.sha256}")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isSymbolicLink(file: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26AtomicJournalIO.isSymlink(file)
        } else {
            false
        }
    }

    private fun replaceFileLegacy(tempFile: File, targetFile: File, prevFile: File) {
        if (prevFile.exists()) {
            prevFile.delete()
        }
        var movedOldToPrev = false
        if (targetFile.exists()) {
            if (!targetFile.renameTo(prevFile)) {
                throw IOException("Failed to preserve prior recovery journal during update.")
            }
            movedOldToPrev = true
        }
        if (!tempFile.renameTo(targetFile)) {
            if (movedOldToPrev && prevFile.exists()) {
                prevFile.renameTo(targetFile)
            }
            throw IOException("Failed to replace recovery journal atomically.")
        }
        if (prevFile.exists()) {
            prevFile.delete()
        }
    }
}

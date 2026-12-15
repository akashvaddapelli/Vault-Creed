package com.example.data.storage.db

import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import org.json.JSONObject

/**
 * Classifies and non-destructively migrates legacy note version snapshots (B20)
 * and legacy email attachments (B21) stored in v1 SQLite metadata without altering
 * the Room table schema or deleting any user records.
 */
object VaultLegacyClassifier {

    private val LEGACY_SNAPSHOT_ID_REGEX = Regex("^.+_v\\d+$")
    private val LEGACY_SNAPSHOT_TITLE_REGEX = Regex("^Version \\d+ of .+$")

    fun isLegacyNoteSnapshotSignature(
        id: String,
        title: String,
        category: String,
        payloadType: String
    ): Boolean {
        if (category != VaultCategoryType.NOTES.name || payloadType != "GENERIC") return false
        return LEGACY_SNAPSHOT_ID_REGEX.matches(id) || LEGACY_SNAPSHOT_TITLE_REGEX.matches(title)
    }

    fun inferParentNoteId(snapshotId: String, payloadJson: JSONObject): String? {
        val explicit = payloadJson.optString("parentNoteId").takeIf { it.isNotBlank() }
        if (explicit != null) return explicit
        return if (LEGACY_SNAPSHOT_ID_REGEX.matches(snapshotId)) {
            snapshotId.substringBeforeLast("_v").takeIf { it.isNotBlank() }
        } else {
            null
        }
    }

    fun isNoteVersionSnapshot(entity: VaultItemEntity): Boolean {
        if (entity.status == VaultItemStatus.VERSION_SNAPSHOT.name) return true
        val json = parseJsonSafely(entity.payloadMetadataJson)
        if (json.optBoolean("isVersionSnapshot", false)) return true
        return isLegacyNoteSnapshotSignature(
            id = entity.id,
            title = entity.title,
            category = entity.category,
            payloadType = entity.payloadType
        )
    }

    fun isNoteVersionSnapshot(item: BaseVaultItem): Boolean {
        return item.isVersionSnapshot || item.status == VaultItemStatus.VERSION_SNAPSHOT
    }

    fun isEmailAttachment(entity: VaultItemEntity, hasEmailRows: Boolean = false): Boolean {
        if (entity.category == VaultCategoryType.EMAIL_ATTACHMENT.name) return true
        val json = parseJsonSafely(entity.payloadMetadataJson)
        if (json.optString("parentEmailId").isNotBlank()) return true
        return hasEmailRows &&
            entity.category == VaultCategoryType.DOCUMENTS.name &&
            entity.payloadType == "GENERIC"
    }

    fun isEmailAttachment(item: BaseVaultItem): Boolean {
        return item.category == VaultCategoryType.EMAIL_ATTACHMENT || !item.parentEmailId.isNullOrBlank()
    }

    fun isHiddenFromPrimaryVaultViews(entity: VaultItemEntity, hasEmailRows: Boolean = false): Boolean {
        return isNoteVersionSnapshot(entity) || isEmailAttachment(entity, hasEmailRows)
    }

    fun isHiddenFromPrimaryVaultViews(item: BaseVaultItem): Boolean {
        return isNoteVersionSnapshot(item) || isEmailAttachment(item)
    }

    fun parseJsonSafely(rawJson: String): JSONObject {
        if (rawJson.isBlank()) return JSONObject()
        return try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    /**
     * Idempotent, non-destructive in-place data migration for pre-existing v1 databases:
     * - Re-tags legacy note version snapshots (`NOTES` + `GENERIC` matching snapshot pattern)
     *   to `status = VERSION_SNAPSHOT` and records `isVersionSnapshot=true` + `parentNoteId`.
     * - Re-tags legacy email attachments (`DOCUMENTS` + `GENERIC` when `EMAILS` exist or
     *   `parentEmailId` is already present) to `category = EMAIL_ATTACHMENT`.
     * Never drops tables or deletes rows.
     */
    fun migrateLegacyVaultItems(db: SupportSQLiteDatabase) {
        db.beginTransaction()
        try {
            // 1. Migrate legacy note version snapshots
            val snapshotsToUpdate = mutableListOf<Triple<String, String, String>>()
            db.query(
                "SELECT id, title, category, status, payloadType, payloadMetadataJson FROM vault_items " +
                    "WHERE category = ? AND payloadType = ?",
                arrayOf(VaultCategoryType.NOTES.name, "GENERIC")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val title = cursor.getString(1)
                    val category = cursor.getString(2)
                    val status = cursor.getString(3)
                    val payloadType = cursor.getString(4)
                    val rawMeta = cursor.getString(5) ?: "{}"
                    val json = parseJsonSafely(rawMeta)

                    val matches = status == VaultItemStatus.VERSION_SNAPSHOT.name ||
                        json.optBoolean("isVersionSnapshot", false) ||
                        isLegacyNoteSnapshotSignature(id, title, category, payloadType)

                    if (matches) {
                        val needsStatusUpdate = status != VaultItemStatus.VERSION_SNAPSHOT.name
                        val needsFlagUpdate = !json.optBoolean("isVersionSnapshot", false)
                        val inferredParent = inferParentNoteId(id, json)
                        val needsParentUpdate = inferredParent != null &&
                            json.optString("parentNoteId").isBlank()

                        if (needsStatusUpdate || needsFlagUpdate || needsParentUpdate) {
                            json.put("isVersionSnapshot", true)
                            if (inferredParent != null && json.optString("parentNoteId").isBlank()) {
                                json.put("parentNoteId", inferredParent)
                            }
                            snapshotsToUpdate.add(
                                Triple(id, VaultItemStatus.VERSION_SNAPSHOT.name, json.toString())
                            )
                        }
                    }
                }
            }

            snapshotsToUpdate.forEach { (id, newStatus, newMetaJson) ->
                db.execSQL(
                    "UPDATE vault_items SET status = ?, payloadMetadataJson = ? WHERE id = ?",
                    arrayOf<Any>(newStatus, newMetaJson, id)
                )
            }

            // 2. Migrate legacy email attachments
            var hasEmails = false
            db.query(
                "SELECT 1 FROM vault_items WHERE category = ? LIMIT 1",
                arrayOf(VaultCategoryType.EMAILS.name)
            ).use { cursor ->
                hasEmails = cursor.moveToFirst()
            }

            val attachmentsToUpdate = mutableListOf<String>()
            db.query(
                "SELECT id, payloadMetadataJson FROM vault_items WHERE category = ? AND payloadType = ?",
                arrayOf(VaultCategoryType.DOCUMENTS.name, "GENERIC")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val rawMeta = cursor.getString(1) ?: "{}"
                    val json = parseJsonSafely(rawMeta)
                    if (hasEmails || json.optString("parentEmailId").isNotBlank()) {
                        attachmentsToUpdate.add(id)
                    }
                }
            }

            attachmentsToUpdate.forEach { id ->
                db.execSQL(
                    "UPDATE vault_items SET category = ? WHERE id = ?",
                    arrayOf<Any>(VaultCategoryType.EMAIL_ATTACHMENT.name, id)
                )
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

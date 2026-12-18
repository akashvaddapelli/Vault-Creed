package com.example.data.storage.db

import com.example.data.model.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maps between domain models ([BaseVaultItem], [VaultItemPayload], [VaultTag]) and Room database entities.
 * Strictly metadata-only mapping.
 */
object VaultEntityMapper {

    fun toEntity(item: BaseVaultItem, payload: VaultItemPayload? = null): VaultItemEntity {
        val payloadTypeStr = when (payload) {
            is VaultItemPayload.Image -> "IMAGE"
            is VaultItemPayload.Video -> "VIDEO"
            is VaultItemPayload.Document -> "DOCUMENT"
            is VaultItemPayload.Password -> "PASSWORD"
            is VaultItemPayload.Note -> "NOTE"
            is VaultItemPayload.Email -> "EMAIL"
            is VaultItemPayload.Generic, null -> "GENERIC"
        }

        val payloadMetadataJson = JSONObject().apply {
            when (payload) {
                is VaultItemPayload.Image -> {
                    put("width", payload.width)
                    put("height", payload.height)
                    put("orientationDegrees", payload.orientationDegrees)
                    put("mimeType", payload.mimeType)
                    payload.isHdr?.let { put("isHdr", it) }
                    payload.colorSpace?.let { put("colorSpace", it) }
                }
                is VaultItemPayload.Video -> {
                    put("durationMs", payload.durationMs)
                    put("width", payload.width)
                    put("height", payload.height)
                    put("codecPlaceholder", payload.codecPlaceholder)
                    put("frameRatePlaceholder", payload.frameRatePlaceholder.toDouble())
                    put("mimeType", payload.mimeType)
                }
                is VaultItemPayload.Document -> {
                    put("documentType", payload.documentType.name)
                    put("pageCount", payload.pageCount ?: -1)
                    put("mimeType", payload.mimeType)
                    put("extension", payload.extension)
                    put("documentCategory", payload.documentCategory)
                }
                is VaultItemPayload.Password -> {
                    if (payload.encryptedSensitiveFields.isNotBlank()) {
                        put("encryptedFields", payload.encryptedSensitiveFields)
                    }
                    put("encryptedPasswordRef", payload.encryptedPasswordRef)
                    put("passwordStrength", payload.passwordStrength)
                    put("strengthScorePlaceholder", payload.strengthScorePlaceholder)
                    put("passwordFingerprint", payload.passwordFingerprint)
                    put("categoryName", payload.categoryName)
                    put("collectionsJson", payload.collectionsJson)
                    put("expiryIntervalDays", payload.expiryIntervalDays)
                    put("historyJson", payload.historyJson)
                }
                is VaultItemPayload.Note -> {
                    put("encryptedContentRef", payload.encryptedContentRef)
                    put("characterCount", payload.characterCount)
                    put("wordCount", payload.wordCount)
                }
                is VaultItemPayload.Email -> {
                    if (payload.encryptedSensitiveFields.isNotBlank()) {
                        put("encryptedFields", payload.encryptedSensitiveFields)
                    }
                    put("accountName", payload.accountName)
                    put("provider", payload.provider)
                    put("threadCount", payload.threadCount)
                }
                is VaultItemPayload.Generic -> {
                    val propsObj = JSONObject()
                    payload.customProperties.forEach { (k, v) -> propsObj.put(k, v) }
                    put("customProperties", propsObj)
                }
                null -> {}
            }
            if (item.isVersionSnapshot || item.status == VaultItemStatus.VERSION_SNAPSHOT) {
                put("isVersionSnapshot", true)
            }
            item.parentNoteId?.takeIf { it.isNotBlank() }?.let { put("parentNoteId", it) }
            item.parentEmailId?.takeIf { it.isNotBlank() }?.let { put("parentEmailId", it) }
            item.driveFileId?.takeIf { it.isNotBlank() }?.let { put("driveFileId", it) }
            item.deletedAt?.let { put("deletedAt", it) }
            if (item.driveTrashed) {
                put("driveTrashed", true)
            }
        }.toString()

        val tagsJsonArray = JSONArray().apply {
            item.tags.forEach { tag ->
                put(JSONObject().apply {
                    put("id", tag.id)
                    put("name", tag.name)
                    put("colorHex", tag.colorHex)
                    put("iconName", tag.iconName ?: "")
                    put("sortOrder", tag.sortOrder)
                    put("createdAt", tag.createdAt)
                })
            }
        }.toString()

        val permissionsJsonArray = JSONArray().apply {
            item.permissions.forEach { perm -> put(perm.name) }
        }.toString()

        val effectiveStatus = if (item.isVersionSnapshot) {
            VaultItemStatus.VERSION_SNAPSHOT
        } else {
            item.status
        }

        return VaultItemEntity(
            id = item.id,
            title = item.title,
            displayName = item.displayName,
            category = item.category.name,
            createdAt = item.createdAt,
            modifiedAt = item.modifiedAt,
            isFavorite = item.isFavorite,
            isPinned = item.isPinned,
            sizeBytes = item.sizeBytes,
            securityProfileVersion = item.securityProfileVersion,
            status = effectiveStatus.name,
            version = item.version,
            notes = if (payload is VaultItemPayload.Password || item.category == VaultCategoryType.PASSWORDS) "" else item.notes,
            description = item.description,
            ownerId = item.ownerId,
            createdBy = item.createdBy,
            lastModifiedBy = item.lastModifiedBy,
            checksum = item.checksum,
            checksumAlgorithm = item.checksumAlgorithm,
            hasThumbnail = item.hasThumbnail,
            thumbnailVersion = item.thumbnailVersion,
            lastOpenedAt = item.lastOpenedAt,
            lastViewedAt = item.lastViewedAt,
            lastExportedAt = item.lastExportedAt,
            tagsJson = tagsJsonArray,
            permissionsJson = permissionsJsonArray,
            payloadType = payloadTypeStr,
            payloadMetadataJson = payloadMetadataJson
        )
    }

    fun toDomain(entity: VaultItemEntity): BaseVaultItem {
        val tagsList = mutableListOf<VaultTag>()
        try {
            val jsonArr = JSONArray(entity.tagsJson)
            for (i in 0 until jsonArr.length()) {
                val obj = jsonArr.getJSONObject(i)
                tagsList.add(
                    VaultTag(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        colorHex = obj.optString("colorHex", "#3B82F6"),
                        iconName = obj.optString("iconName").takeIf { it.isNotEmpty() },
                        sortOrder = obj.optInt("sortOrder", 0),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {}

        val permissionsList = mutableListOf<VaultPermission>()
        try {
            val permArr = JSONArray(entity.permissionsJson)
            for (i in 0 until permArr.length()) {
                val permName = permArr.getString(i)
                try {
                    permissionsList.add(VaultPermission.valueOf(permName))
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}

        val payloadJson = VaultLegacyClassifier.parseJsonSafely(entity.payloadMetadataJson)
        val parentEmailId = payloadJson.optString("parentEmailId").takeIf { it.isNotBlank() }
        val isSnapshot = VaultLegacyClassifier.isNoteVersionSnapshot(entity)
        val parentNoteId = if (isSnapshot) {
            VaultLegacyClassifier.inferParentNoteId(entity.id, payloadJson)
        } else {
            payloadJson.optString("parentNoteId").takeIf { it.isNotBlank() }
        }

        val parsedCategory = try {
            VaultCategoryType.valueOf(entity.category)
        } catch (_: Exception) {
            VaultCategoryType.CUSTOM
        }
        val categoryEnum = if (parentEmailId != null && parsedCategory == VaultCategoryType.DOCUMENTS && entity.payloadType == "GENERIC") {
            VaultCategoryType.EMAIL_ATTACHMENT
        } else {
            parsedCategory
        }

        val statusEnum = if (isSnapshot) {
            VaultItemStatus.VERSION_SNAPSHOT
        } else {
            try {
                VaultItemStatus.valueOf(entity.status)
            } catch (_: Exception) {
                VaultItemStatus.ACTIVE
            }
        }

        val driveFileId = payloadJson.optString("driveFileId").takeIf { it.isNotBlank() }
        val deletedAt = if (payloadJson.has("deletedAt") && !payloadJson.isNull("deletedAt")) {
            payloadJson.optLong("deletedAt").takeIf { it > 0L }
        } else {
            null
        }

            val driveTrashed = payloadJson.optBoolean("driveTrashed", false)

        return BaseVaultItem(
            id = entity.id,
            title = entity.title,
            displayName = entity.displayName,
            category = categoryEnum,
            createdAt = entity.createdAt,
            modifiedAt = entity.modifiedAt,
            isFavorite = entity.isFavorite,
            isPinned = entity.isPinned,
            tags = tagsList,
            sizeBytes = entity.sizeBytes,
            securityProfileVersion = entity.securityProfileVersion,
            status = statusEnum,
            version = entity.version,
            notes = entity.notes,
            description = entity.description,
            ownerId = entity.ownerId,
            createdBy = entity.createdBy,
            lastModifiedBy = entity.lastModifiedBy,
            checksum = entity.checksum,
            checksumAlgorithm = entity.checksumAlgorithm,
            hasThumbnail = entity.hasThumbnail,
            thumbnailVersion = entity.thumbnailVersion,
            lastOpenedAt = entity.lastOpenedAt,
            lastViewedAt = entity.lastViewedAt,
            lastExportedAt = entity.lastExportedAt,
            permissions = if (permissionsList.isEmpty()) listOf(VaultPermission.OWNER) else permissionsList,
            isVersionSnapshot = isSnapshot,
            parentNoteId = parentNoteId,
            parentEmailId = parentEmailId,
            driveFileId = driveFileId,
            deletedAt = deletedAt,
            driveTrashed = driveTrashed
        )
    }

    fun toPayloadDomain(entity: VaultItemEntity): VaultItemPayload {
        val baseItem = toDomain(entity)
        val json = try { JSONObject(entity.payloadMetadataJson) } catch (_: Exception) { JSONObject() }

        return when (entity.payloadType) {
            "IMAGE" -> VaultItemPayload.Image(
                metadata = baseItem,
                width = json.optInt("width", 0),
                height = json.optInt("height", 0),
                orientationDegrees = json.optInt("orientationDegrees", 0),
                mimeType = json.optString("mimeType", "image/jpeg"),
                isHdr = if (json.has("isHdr") && !json.isNull("isHdr")) json.optBoolean("isHdr") else null,
                colorSpace = json.optString("colorSpace").takeIf { it.isNotEmpty() }
            )
            "VIDEO" -> VaultItemPayload.Video(
                metadata = baseItem,
                durationMs = json.optLong("durationMs", 0L),
                width = json.optInt("width", 0),
                height = json.optInt("height", 0),
                codecPlaceholder = json.optString("codecPlaceholder", "h264"),
                frameRatePlaceholder = json.optDouble("frameRatePlaceholder", 30.0).toFloat(),
                mimeType = json.optString("mimeType", "video/mp4")
            )
            "DOCUMENT" -> VaultItemPayload.Document(
                metadata = baseItem,
                documentType = try { DocumentType.valueOf(json.optString("documentType", "PDF")) } catch (_: Exception) { DocumentType.PDF },
                pageCount = json.optInt("pageCount", -1).takeIf { it >= 0 },
                mimeType = json.optString("mimeType", "application/pdf"),
                extension = json.optString("extension", ""),
                documentCategory = json.optString("documentCategory", "Other")
            )
            "PASSWORD" -> {
                val encryptedFields = json.optString("encryptedFields", "")
                VaultItemPayload.Password(
                    metadata = baseItem,
                    websiteUrl = if (encryptedFields.isBlank()) json.optString("websiteUrl", "") else "",
                    username = if (encryptedFields.isBlank()) json.optString("username", "") else "",
                    email = if (encryptedFields.isBlank()) json.optString("email", "") else "",
                    encryptedPasswordRef = json.optString("encryptedPasswordRef", ""),
                    recoveryEmail = if (encryptedFields.isBlank()) json.optString("recoveryEmail", "") else "",
                    passwordStrength = json.optString("passwordStrength", "Medium"),
                    strengthScorePlaceholder = json.optInt("strengthScorePlaceholder", 0),
                    passwordFingerprint = json.optString("passwordFingerprint", ""),
                    categoryName = json.optString("categoryName", "Personal"),
                    collectionsJson = json.optString("collectionsJson", "[]"),
                    expiryIntervalDays = json.optLong("expiryIntervalDays", 0L),
                    historyJson = json.optString("historyJson", "[]"),
                    encryptedSensitiveFields = encryptedFields
                )
            }
            "NOTE" -> VaultItemPayload.Note(
                metadata = baseItem,
                encryptedContentRef = json.optString("encryptedContentRef", ""),
                characterCount = json.optInt("characterCount", 0),
                wordCount = json.optInt("wordCount", 0)
            )
            "EMAIL" -> {
                val encryptedFields = json.optString("encryptedFields", "")
                VaultItemPayload.Email(
                    metadata = baseItem,
                    emailAddress = if (encryptedFields.isBlank()) json.optString("emailAddress", "") else "",
                    accountName = json.optString("accountName", ""),
                    provider = json.optString("provider", "Generic IMAP/SMTP"),
                    recoveryEmail = if (encryptedFields.isBlank()) json.optString("recoveryEmail", "") else "",
                    threadCount = json.optInt("threadCount", 1),
                    encryptedSensitiveFields = encryptedFields
                )
            }
            else -> VaultItemPayload.Generic(
                metadata = baseItem
            )
        }
    }
}

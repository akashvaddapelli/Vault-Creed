package com.example.data.vault.note.model

import org.json.JSONArray
import org.json.JSONObject

data class NoteVersion(
    val versionNumber: Int,
    val timestamp: Long,
    val modificationSummary: String,
    val encryptedContentRef: String
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("versionNumber", versionNumber)
            put("timestamp", timestamp)
            put("modificationSummary", modificationSummary)
            put("encryptedContentRef", encryptedContentRef)
        }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): NoteVersion {
            return NoteVersion(
                versionNumber = json.optInt("versionNumber", 1),
                timestamp = json.optLong("timestamp", System.currentTimeMillis()),
                modificationSummary = json.optString("modificationSummary", ""),
                encryptedContentRef = json.optString("encryptedContentRef", "")
            )
        }
    }
}

data class NoteContentPayload(
    val markdownContent: String,
    val plainTextContent: String,
    val wordCount: Int,
    val readingTimeEstimate: String,
    val colorAccent: String = "#3B82F6",
    val reminderPlaceholder: String? = null,
    val versions: List<NoteVersion> = emptyList()
) {
    fun toJsonString(): String {
        val json = JSONObject().apply {
            put("markdownContent", markdownContent)
            put("plainTextContent", plainTextContent)
            put("wordCount", wordCount)
            put("readingTimeEstimate", readingTimeEstimate)
            put("colorAccent", colorAccent)
            put("reminderPlaceholder", reminderPlaceholder ?: "")
            
            val versionsArray = JSONArray()
            versions.forEach { version ->
                versionsArray.put(version.toJsonObject())
            }
            put("versions", versionsArray)
        }
        return json.toString()
    }

    companion object {
        fun fromJsonString(jsonStr: String): NoteContentPayload {
            val json = try { JSONObject(jsonStr) } catch (_: Exception) { JSONObject() }
            val versionsList = mutableListOf<NoteVersion>()
            val versionsArray = json.optJSONArray("versions")
            if (versionsArray != null) {
                for (i in 0 until versionsArray.length()) {
                    val obj = versionsArray.optJSONObject(i)
                    if (obj != null) {
                        versionsList.add(NoteVersion.fromJsonObject(obj))
                    }
                }
            }
            val plainText = json.optString("plainTextContent", "")
            val parsedWordCount = if (json.has("wordCount")) {
                json.optInt("wordCount", 0)
            } else {
                com.example.data.vault.note.ReadingTimeCalculator.calculateWordCount(plainText)
            }
            val parsedReadingTime = json.optString("readingTimeEstimate", "").takeIf { it.isNotBlank() }
                ?: com.example.data.vault.note.ReadingTimeCalculator.formatReadingTime(parsedWordCount)
            return NoteContentPayload(
                markdownContent = json.optString("markdownContent", ""),
                plainTextContent = plainText,
                wordCount = parsedWordCount,
                readingTimeEstimate = parsedReadingTime,
                colorAccent = json.optString("colorAccent", "#3B82F6"),
                reminderPlaceholder = json.optString("reminderPlaceholder").takeIf { it.isNotEmpty() },
                versions = versionsList
            )
        }
    }
}

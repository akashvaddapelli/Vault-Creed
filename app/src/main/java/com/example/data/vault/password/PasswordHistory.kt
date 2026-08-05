package com.example.data.vault.password

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PasswordHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val encryptedPassword: String,
    val timestamp: Long = System.currentTimeMillis(),
    val reason: String = "Password Update"
)

/**
 * Encrypted password history manager.
 * Ensures previous passwords are standardly preserved as encrypted history entries without overwriting.
 */
object PasswordHistoryManager {

    fun parseHistoryJson(jsonStr: String): List<PasswordHistoryEntry> {
        if (jsonStr.isBlank()) return emptyList()
        val list = mutableListOf<PasswordHistoryEntry>()
        try {
            val jsonArray = JSONArray(jsonStr)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                list.add(
                    PasswordHistoryEntry(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        encryptedPassword = obj.optString("encryptedPassword", ""),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        reason = obj.optString("reason", "Password Update")
                    )
                )
            }
        } catch (_: Exception) {}
        return list.sortedByDescending { it.timestamp }
    }

    fun toHistoryJson(history: List<PasswordHistoryEntry>): String {
        val jsonArray = JSONArray()
        history.forEach { entry ->
            jsonArray.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("encryptedPassword", entry.encryptedPassword)
                    put("timestamp", entry.timestamp)
                    put("reason", entry.reason)
                }
            )
        }
        return jsonArray.toString()
    }

    fun addHistoryEntry(
        existingHistoryJson: String,
        encryptedOldPassword: String,
        reason: String = "Password Update"
    ): String {
        if (encryptedOldPassword.isEmpty()) return existingHistoryJson
        val existingList = parseHistoryJson(existingHistoryJson).toMutableList()
        existingList.add(
            PasswordHistoryEntry(
                encryptedPassword = encryptedOldPassword,
                timestamp = System.currentTimeMillis(),
                reason = reason
            )
        )
        return toHistoryJson(existingList)
    }
}

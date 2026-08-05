package com.example.data.vault.password

import org.json.JSONArray

/**
 * Metadata-only Collections grouping for Password Vault credentials.
 * Examples: Important, Family, Business, Travel, Archived.
 *
 * Prevents password entry duplication by tagging metadata.
 */
object PasswordCollection {
    val DEFAULTS = listOf(
        "Important",
        "Family",
        "Business",
        "Travel",
        "Archived"
    )

    fun parseCollectionsJson(jsonStr: String): List<String> {
        if (jsonStr.isBlank()) return emptyList()
        val list = mutableListOf<String>()
        try {
            val jsonArray = JSONArray(jsonStr)
            for (i in 0 until jsonArray.length()) {
                list.add(jsonArray.getString(i))
            }
        } catch (_: Exception) {}
        return list
    }

    fun toCollectionsJson(collections: List<String>): String {
        val jsonArray = JSONArray()
        collections.distinct().forEach { jsonArray.put(it) }
        return jsonArray.toString()
    }
}

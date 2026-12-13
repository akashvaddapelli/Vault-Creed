package com.example.data.vault.note

import kotlin.math.ceil

object ReadingTimeCalculator {
    const val WORDS_PER_MINUTE = 200

    fun calculateWordCount(text: String): Int {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0
        return trimmed.split(Regex("\\s+")).size
    }

    fun readingTimeMinutes(wordCount: Int): Int {
        if (wordCount <= 0) return 0
        return ceil(wordCount.toDouble() / WORDS_PER_MINUTE).toInt().coerceAtLeast(1)
    }

    fun formatReadingTime(wordCount: Int): String {
        val minutes = readingTimeMinutes(wordCount)
        return if (minutes <= 0) "0 min read" else "$minutes min read"
    }
}

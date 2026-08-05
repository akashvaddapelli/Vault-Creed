package com.example.data.storage.impl

import android.content.Context
import com.example.data.storage.contract.ThumbnailService
import java.io.File

/**
 * Implementation of [ThumbnailService] managing thumbnail availability metadata references and thumbnail directory cache.
 */
class ThumbnailServiceImpl(
    private val context: Context
) : ThumbnailService {

    private val thumbnailDir: File by lazy {
        File(File(context.filesDir, "vault"), "thumbnails").apply {
            if (!exists()) mkdirs()
        }
    }

    override suspend fun getThumbnailPath(itemId: String): Result<String?> {
        val thumbFile = File(thumbnailDir, "$itemId.thumb")
        return if (thumbFile.exists()) {
            Result.success(thumbFile.absolutePath)
        } else {
            Result.success(null)
        }
    }

    override suspend fun hasThumbnail(itemId: String): Boolean {
        return File(thumbnailDir, "$itemId.thumb").exists()
    }

    override suspend fun invalidateThumbnail(itemId: String): Result<Unit> {
        return try {
            val thumbFile = File(thumbnailDir, "$itemId.thumb")
            if (thumbFile.exists()) thumbFile.delete()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun clearThumbnailCache(): Result<Unit> {
        return try {
            thumbnailDir.listFiles()?.forEach { it.delete() }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

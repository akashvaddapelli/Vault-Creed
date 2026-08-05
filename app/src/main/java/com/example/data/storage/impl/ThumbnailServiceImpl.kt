package com.example.data.storage.impl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.ThumbnailService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Implementation of [ThumbnailService] managing encrypted thumbnail generation, storage, and retrieval.
 */
class ThumbnailServiceImpl(
    private val context: Context,
    private val encryptionService: EncryptionService = EncryptionServiceImpl()
) : ThumbnailService {

    private val thumbnailDir: File by lazy {
        File(File(context.filesDir, "vault"), "thumbnails").apply {
            if (!exists()) mkdirs()
        }
    }

    override suspend fun generateAndStoreThumbnail(
        itemId: String,
        rawImageBytes: ByteArray
    ): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                // Decode bounds to calculate sample size
                val options = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, options)

                val maxDim = 256
                var sampleSize = 1
                while (options.outWidth / sampleSize > maxDim || options.outHeight / sampleSize > maxDim) {
                    sampleSize *= 2
                }

                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                }
                val decodedBitmap = BitmapFactory.decodeByteArray(rawImageBytes, 0, rawImageBytes.size, decodeOptions)
                    ?: return@withContext Result.failure(Exception("Failed to decode raw bitmap for thumbnail"))

                // Scale down bitmap
                val width = decodedBitmap.width
                val height = decodedBitmap.height
                val aspect = if (width > 0) height.toFloat() / width.toFloat() else 1f
                val targetW = if (width >= height) maxDim else (maxDim / aspect).toInt().coerceAtLeast(1)
                val targetH = if (width >= height) (maxDim * aspect).toInt().coerceAtLeast(1) else maxDim

                val scaledBitmap = Bitmap.createScaledBitmap(decodedBitmap, targetW, targetH, true)
                if (scaledBitmap != decodedBitmap) {
                    decodedBitmap.recycle()
                }

                // Compress bitmap to JPEG stream
                val stream = ByteArrayOutputStream()
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                scaledBitmap.recycle()
                val thumbBytes = stream.toByteArray()

                // Encrypt thumbnail payload using existing EncryptionService
                val encryptResult = encryptionService.encrypt(thumbBytes)
                thumbBytes.fill(0) // Zero memory buffer immediately

                val encryptedBytes = encryptResult.getOrElse {
                    return@withContext Result.failure(it)
                }

                // Store encrypted thumbnail payload
                val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
                thumbFile.writeBytes(encryptedBytes)

                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun generatePdfThumbnail(itemId: String, pdfBytes: ByteArray): Result<Unit> {
        return withContext(Dispatchers.IO) {
            var tempPdfFile: File? = null
            var pdfRenderer: android.graphics.pdf.PdfRenderer? = null
            var pfd: android.os.ParcelFileDescriptor? = null
            var bitmap: Bitmap? = null
            try {
                tempPdfFile = File.createTempFile("pdf_thumb_$itemId", ".pdf", context.cacheDir)
                tempPdfFile.writeBytes(pdfBytes)
                pfd = android.os.ParcelFileDescriptor.open(tempPdfFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                pdfRenderer = android.graphics.pdf.PdfRenderer(pfd)
                if (pdfRenderer.pageCount > 0) {
                    val page = pdfRenderer.openPage(0)
                    val width = page.width
                    val height = page.height
                    val maxDim = 256
                    val aspect = if (width > 0) height.toFloat() / width.toFloat() else 1f
                    val targetW = if (width >= height) maxDim else (maxDim / aspect).toInt().coerceAtLeast(1)
                    val targetH = if (width >= height) (maxDim * aspect).toInt().coerceAtLeast(1) else maxDim

                    bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                    page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    page.close()

                    val stream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                    val thumbBytes = stream.toByteArray()

                    val encryptResult = encryptionService.encrypt(thumbBytes)
                    thumbBytes.fill(0)
                    val encryptedBytes = encryptResult.getOrThrow()

                    val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
                    thumbFile.writeBytes(encryptedBytes)
                    Result.success(Unit)
                } else {
                    Result.failure(Exception("PDF has no pages"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                bitmap?.recycle()
                pdfRenderer?.close()
                pfd?.close()
                tempPdfFile?.delete()
            }
        }
    }

    override suspend fun generateVideoThumbnail(itemId: String, sourceUriOrPath: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            var retriever: android.media.MediaMetadataRetriever? = null
            var frameBitmap: Bitmap? = null
            try {
                retriever = android.media.MediaMetadataRetriever()
                if (sourceUriOrPath.startsWith("content://") || sourceUriOrPath.startsWith("file://")) {
                    retriever.setDataSource(context, android.net.Uri.parse(sourceUriOrPath))
                } else {
                    retriever.setDataSource(sourceUriOrPath)
                }

                frameBitmap = retriever.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.frameAtTime

                if (frameBitmap != null) {
                    processAndStoreThumbnail(itemId, frameBitmap)
                } else {
                    Result.failure(Exception("Failed to extract frame from video"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                frameBitmap?.recycle()
                try { retriever?.release() } catch (_: Exception) {}
            }
        }
    }

    override suspend fun generateVideoThumbnailFromBytes(itemId: String, videoBytes: ByteArray): Result<Unit> {
        return withContext(Dispatchers.IO) {
            var tempFile: File? = null
            try {
                tempFile = File.createTempFile("vid_thumb_$itemId", ".tmp", context.cacheDir)
                tempFile.writeBytes(videoBytes)
                val res = generateVideoThumbnail(itemId, tempFile.absolutePath)
                res
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                tempFile?.delete()
            }
        }
    }

    private suspend fun processAndStoreThumbnail(itemId: String, sourceBitmap: Bitmap): Result<Unit> {
        return try {
            val maxDim = 256
            val width = sourceBitmap.width
            val height = sourceBitmap.height
            val aspect = if (width > 0) height.toFloat() / width.toFloat() else 1f
            val targetW = if (width >= height) maxDim else (maxDim / aspect).toInt().coerceAtLeast(1)
            val targetH = if (width >= height) (maxDim * aspect).toInt().coerceAtLeast(1) else maxDim

            val scaledBitmap = Bitmap.createScaledBitmap(sourceBitmap, targetW, targetH, true)
            val stream = ByteArrayOutputStream()
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
            if (scaledBitmap != sourceBitmap) scaledBitmap.recycle()

            val thumbBytes = stream.toByteArray()
            val encryptResult = encryptionService.encrypt(thumbBytes)
            thumbBytes.fill(0)
            val encryptedBytes = encryptResult.getOrThrow()

            val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
            thumbFile.writeBytes(encryptedBytes)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getDecryptedThumbnailBitmap(itemId: String): Result<Bitmap?> {
        return withContext(Dispatchers.IO) {
            try {
                val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
                if (!thumbFile.exists()) {
                    return@withContext Result.success(null)
                }

                val encryptedBytes = thumbFile.readBytes()
                val decryptResult = encryptionService.decrypt(encryptedBytes)
                val decryptedBytes = decryptResult.getOrElse {
                    return@withContext Result.failure(it)
                }

                val bitmap = BitmapFactory.decodeByteArray(decryptedBytes, 0, decryptedBytes.size)
                decryptedBytes.fill(0) // Zero memory buffer immediately after bitmap creation

                Result.success(bitmap)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun getThumbnailPath(itemId: String): Result<String?> {
        val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
        return if (thumbFile.exists()) {
            Result.success("vault://thumbnails/$itemId.thumb.enc")
        } else {
            Result.success(null)
        }
    }

    override suspend fun hasThumbnail(itemId: String): Boolean {
        return File(thumbnailDir, "$itemId.thumb.enc").exists()
    }

    override suspend fun invalidateThumbnail(itemId: String): Result<Unit> {
        return try {
            val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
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

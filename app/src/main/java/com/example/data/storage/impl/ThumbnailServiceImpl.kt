package com.example.data.storage.impl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.ThumbnailService
import com.example.ui.settings.RestoreRecoveryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Implementation of [ThumbnailService] managing encrypted thumbnail generation, storage, and retrieval.
 */
class ThumbnailServiceImpl(
    private val context: Context,
    private val encryptionService: EncryptionService = EncryptionServiceImpl(),
    private val videoFrameExtractor: ((String) -> Bitmap?)? = null
) : ThumbnailService {

    private fun ensureVaultReconciled() {
        RestoreRecoveryManager.ensureReconciledOrThrow(context.applicationContext)
    }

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
                ensureVaultReconciled()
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
                ensureVaultReconciled()
                tempPdfFile = createThumbnailTempFile(context, "pdf_thumb_${sanitizeTempPrefix(itemId)}", ".pdf")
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
                try { bitmap?.recycle() } catch (_: Exception) {}
                try { pdfRenderer?.close() } catch (_: Exception) {}
                try { pfd?.close() } catch (_: Exception) {}
                cleanupTempFile(tempPdfFile)
            }
        }
    }

    override suspend fun generateVideoThumbnail(itemId: String, sourceUriOrPath: String): Result<Unit> {
        return withContext(Dispatchers.IO) {
            var retriever: android.media.MediaMetadataRetriever? = null
            var frameBitmap: Bitmap? = null
            try {
                if (videoFrameExtractor != null) {
                    frameBitmap = videoFrameExtractor.invoke(sourceUriOrPath)
                } else {
                    retriever = android.media.MediaMetadataRetriever()
                    if (sourceUriOrPath.startsWith("content://") || sourceUriOrPath.startsWith("file://")) {
                        retriever.setDataSource(context, android.net.Uri.parse(sourceUriOrPath))
                    } else {
                        retriever.setDataSource(sourceUriOrPath)
                    }

                    frameBitmap = retriever.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                }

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
                ensureVaultReconciled()
                tempFile = createThumbnailTempFile(context, "vid_thumb_${sanitizeTempPrefix(itemId)}", ".tmp")
                tempFile.writeBytes(videoBytes)
                val res = generateVideoThumbnail(itemId, tempFile.absolutePath)
                res
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                cleanupTempFile(tempFile)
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
                ensureVaultReconciled()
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
        ensureVaultReconciled()
        val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
        return if (thumbFile.exists()) {
            Result.success("vault://thumbnails/$itemId.thumb.enc")
        } else {
            Result.success(null)
        }
    }

    override suspend fun hasThumbnail(itemId: String): Boolean {
        ensureVaultReconciled()
        return File(thumbnailDir, "$itemId.thumb.enc").exists()
    }

    override suspend fun invalidateThumbnail(itemId: String): Result<Unit> {
        return try {
            ensureVaultReconciled()
            val thumbFile = File(thumbnailDir, "$itemId.thumb.enc")
            if (thumbFile.exists()) thumbFile.delete()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun clearThumbnailCache(): Result<Unit> {
        return try {
            ensureVaultReconciled()
            thumbnailDir.listFiles()?.forEach { it.delete() }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        const val THUMBNAIL_TEMP_DIR_NAME = "thumbnail_temp"

        private fun sanitizeTempPrefix(raw: String): String {
            val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "_")
            return cleaned.ifEmpty { "item" }.take(40)
        }

        fun getThumbnailTempDir(context: Context): File = getThumbnailTempDir(context.cacheDir)

        fun getThumbnailTempDir(baseCacheDir: File): File {
            val dir = File(baseCacheDir, THUMBNAIL_TEMP_DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return dir
        }

        fun createThumbnailTempFile(context: Context, prefix: String, suffix: String): File {
            return createThumbnailTempFile(context.cacheDir, prefix, suffix)
        }

        fun createThumbnailTempFile(baseCacheDir: File, prefix: String, suffix: String): File {
            val dir = getThumbnailTempDir(baseCacheDir)
            val normalizedPrefix = if (prefix.length >= 3) prefix else "th_$prefix"
            return File.createTempFile(normalizedPrefix, suffix, dir).apply {
                deleteOnExit()
            }
        }

        fun cleanupTempFile(file: File?) {
            if (file == null || !file.exists()) return
            try {
                if (file.isDirectory) {
                    file.listFiles()?.forEach { child -> cleanupTempFile(child) }
                } else {
                    val len = file.length()
                    if (len > 0L) {
                        try {
                            RandomAccessFile(file, "rw").use { raf ->
                                val chunkSize = len.coerceAtMost(64L * 1024L).toInt()
                                val zeroBuffer = ByteArray(chunkSize)
                                var remaining = len
                                raf.seek(0L)
                                while (remaining > 0L) {
                                    val toWrite = remaining.coerceAtMost(chunkSize.toLong()).toInt()
                                    raf.write(zeroBuffer, 0, toWrite)
                                    remaining -= toWrite
                                }
                            }
                        } catch (_: Exception) {
                            try {
                                val zeroBuffer = ByteArray(len.coerceAtMost(64L * 1024L).toInt())
                                FileOutputStream(file).use { it.write(zeroBuffer) }
                            } catch (_: Exception) {}
                        }
                    }
                }
                file.delete()
            } catch (_: Exception) {}
        }

        fun purgeThumbnailTempFiles(context: Context) {
            purgeThumbnailTempFiles(context.cacheDir)
        }

        fun purgeThumbnailTempFiles(baseCacheDir: File) {
            try {
                val dir = File(baseCacheDir, THUMBNAIL_TEMP_DIR_NAME)
                if (dir.exists()) {
                    dir.listFiles()?.forEach { file ->
                        cleanupTempFile(file)
                    }
                }
            } catch (_: Exception) {}
        }
    }
}

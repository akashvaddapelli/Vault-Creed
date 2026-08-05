package com.example.data.vault.image

import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.vault.image.model.ExtractedImageMetadata

/**
 * Extract safe structural image metadata from an Android Content Uri.
 * Strictly extracts width, height, orientation, mime type, size, and display name.
 * Personal EXIF information (e.g. GPS coordinates, camera serial numbers, user tags) is deliberately omitted to uphold privacy.
 */
class ImageMetadataExtractor(private val context: Context) {

    fun extractMetadata(uri: Uri, providedMimeType: String? = null): Result<ExtractedImageMetadata> {
        return try {
            val contentResolver = context.contentResolver

            var displayName = "image_${System.currentTimeMillis()}.jpg"
            var sizeBytes = 0L

            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx != -1) {
                        val queriedName = cursor.getString(nameIdx)
                        if (!queriedName.isNullOrBlank()) displayName = queriedName
                    }
                    if (sizeIdx != -1) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

            val queryMime = contentResolver.getType(uri) ?: providedMimeType
            val mimeType = ImageFormatValidator.normalizeMimeType(queryMime, displayName)

            var width = 0
            var height = 0
            contentResolver.openInputStream(uri)?.use { stream ->
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(stream, null, options)
                width = options.outWidth
                height = options.outHeight
            }

            if (sizeBytes == 0L) {
                contentResolver.openInputStream(uri)?.use { stream ->
                    sizeBytes = stream.available().toLong()
                }
            }

            var orientationDegrees = 0
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val exifInterface = ExifInterface(stream)
                    val orientation = exifInterface.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                    orientationDegrees = when (orientation) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                }
            } catch (_: Exception) {
                // Non-fatal if EXIF reading fails
            }

            val now = System.currentTimeMillis()

            Result.success(
                ExtractedImageMetadata(
                    displayName = displayName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    width = width,
                    height = height,
                    orientationDegrees = orientationDegrees,
                    dateCreated = now,
                    dateModified = now
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

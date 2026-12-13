package com.example.data.vault.image

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.example.data.vault.image.model.ExtractedImageMetadata

/**
 * Extract safe structural image metadata from an Android Content Uri.
 * Strictly extracts width, height, orientation, mime type, size, color space/HDR flag, and display name.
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
            var colorSpaceName: String? = null
            var isHdr: Boolean? = null
            contentResolver.openInputStream(uri)?.use { stream ->
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(stream, null, options)
                width = options.outWidth
                height = options.outHeight
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val cs = options.outColorSpace
                    if (cs != null) {
                        colorSpaceName = cs.name
                        isHdr = when {
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                                (cs == ColorSpace.get(ColorSpace.Named.BT2020_HLG) ||
                                    cs == ColorSpace.get(ColorSpace.Named.BT2020_PQ)) -> true
                            cs.name.contains("HLG", ignoreCase = true) ||
                                cs.name.contains("PQ", ignoreCase = true) ||
                                cs.name.contains("HDR", ignoreCase = true) -> true
                            else -> false
                        }
                    }
                }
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
                    dateModified = now,
                    isHdr = isHdr,
                    colorSpace = colorSpaceName
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

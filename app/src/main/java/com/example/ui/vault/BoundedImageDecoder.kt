package com.example.ui.vault

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Memory-safe image decoder that reads bounds before allocating pixel memory,
 * computes a power-of-two `inSampleSize` to fit within [maxDimensionPx], and
 * maps OOM or malformed inputs into safe failure states instead of crashing.
 */
object BoundedImageDecoder {

    const val DEFAULT_MAX_DIMENSION_PX = 2048

    sealed interface DecodeResult {
        data class Success(
            val bitmap: Bitmap,
            val inSampleSize: Int,
            val originalWidth: Int,
            val originalHeight: Int
        ) : DecodeResult

        data class OutOfMemory(
            val message: String = "Image is too large to display safely in memory."
        ) : DecodeResult

        data class InvalidOrCorrupt(
            val message: String = "Image file is malformed or unreadable."
        ) : DecodeResult
    }

    fun calculateInSampleSize(
        width: Int,
        height: Int,
        maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX
    ): Int {
        if (width <= 0 || height <= 0 || maxDimensionPx <= 0) return 1
        var sampleSize = 1
        while (((width + sampleSize - 1) / sampleSize) > maxDimensionPx ||
            ((height + sampleSize - 1) / sampleSize) > maxDimensionPx
        ) {
            sampleSize *= 2
        }
        return sampleSize.coerceAtLeast(1)
    }

    fun decodeByteArrayBounded(
        bytes: ByteArray,
        maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
        decodeFn: (ByteArray, BitmapFactory.Options) -> Bitmap? = { data, opts ->
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        }
    ): DecodeResult {
        if (bytes.isEmpty()) {
            return DecodeResult.InvalidOrCorrupt()
        }
        return try {
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            decodeFn(bytes, boundsOptions)

            val outWidth = boundsOptions.outWidth
            val outHeight = boundsOptions.outHeight
            if (outWidth <= 0 || outHeight <= 0) {
                return DecodeResult.InvalidOrCorrupt()
            }

            val sampleSize = calculateInSampleSize(outWidth, outHeight, maxDimensionPx)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
            val bitmap = decodeFn(bytes, decodeOptions)
                ?: return DecodeResult.InvalidOrCorrupt()

            DecodeResult.Success(
                bitmap = bitmap,
                inSampleSize = sampleSize,
                originalWidth = outWidth,
                originalHeight = outHeight
            )
        } catch (_: OutOfMemoryError) {
            DecodeResult.OutOfMemory()
        } catch (e: Exception) {
            DecodeResult.InvalidOrCorrupt("Failed to decode image data: ${e.message ?: "Unknown error"}")
        }
    }
}

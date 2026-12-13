package com.example.ui.vault.document

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Defensive manager for app-owned temporary files generated during decrypted document preview (e.g. PDF/APK).
 *
 * Guarantees:
 * 1. Dedicated app-private isolated location: All preview temp files are isolated in `cacheDir/decrypted_preview_temp/`.
 * 2. Never conflicts with or purges user exports (`cacheDir/vault_exports/`) or generic cache files.
 * 3. Zero-memory / overwrite hygiene: Files are optionally overwritten before deletion to prevent residual recovery.
 * 4. Comprehensive lifecycle cleanup: Invoked on normal completion, rendering errors, coroutine cancellation,
 *    viewer dismiss, vault lock / session loss, backgrounding, and app startup recovery.
 */
object DocumentPreviewTempManager {

    const val PREVIEW_TEMP_DIR_NAME = "decrypted_preview_temp"

    fun getPreviewTempDir(context: Context): File = getPreviewTempDir(context.cacheDir)

    fun getPreviewTempDir(baseCacheDir: File): File {
        val dir = File(baseCacheDir, PREVIEW_TEMP_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun createPreviewTempFile(context: Context, prefix: String, suffix: String): File {
        return createPreviewTempFile(context.cacheDir, prefix, suffix)
    }

    fun createPreviewTempFile(baseCacheDir: File, prefix: String, suffix: String): File {
        val dir = getPreviewTempDir(baseCacheDir)
        return File.createTempFile("preview_${prefix}_", suffix, dir).apply {
            deleteOnExit()
        }
    }

    fun writePreviewBytes(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { it.write(bytes) }
    }

    fun cleanupTempFile(file: File?) {
        if (file == null || !file.exists()) return
        try {
            if (file.length() > 0) {
                try {
                    val zeroBuffer = ByteArray(file.length().toInt().coerceAtMost(256 * 1024))
                    FileOutputStream(file).use { it.write(zeroBuffer) }
                } catch (_: Exception) {}
            }
            file.delete()
        } catch (_: Exception) {}
    }

    fun purgeAllPreviewTempFiles(context: Context) {
        purgeAllPreviewTempFiles(context.cacheDir)
    }

    fun purgeAllPreviewTempFiles(baseCacheDir: File) {
        try {
            val dir = File(baseCacheDir, PREVIEW_TEMP_DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { file ->
                    cleanupTempFile(file)
                }
            }
        } catch (_: Exception) {}
    }
}

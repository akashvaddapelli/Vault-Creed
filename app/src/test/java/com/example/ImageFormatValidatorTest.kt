package com.example

import com.example.data.vault.image.ImageFormatValidator
import org.junit.Assert.*
import org.junit.Test

class ImageFormatValidatorTest {

    @Test
    fun testSupportedMimeTypes() {
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/jpeg"))
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/png"))
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/webp"))
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/heif"))
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/heic"))
        assertTrue(ImageFormatValidator.isSupportedMimeType("image/gif"))
        assertFalse(ImageFormatValidator.isSupportedMimeType("video/mp4"))
        assertFalse(ImageFormatValidator.isSupportedMimeType("application/pdf"))
    }

    @Test
    fun testSupportedExtensions() {
        assertTrue(ImageFormatValidator.isSupportedExtension("jpg"))
        assertTrue(ImageFormatValidator.isSupportedExtension("PNG"))
        assertTrue(ImageFormatValidator.isSupportedExtension("webp"))
        assertTrue(ImageFormatValidator.isSupportedExtension("heic"))
        assertFalse(ImageFormatValidator.isSupportedExtension("exe"))
        assertFalse(ImageFormatValidator.isSupportedExtension("mp4"))
    }

    @Test
    fun testNormalizeMimeType() {
        assertEquals("image/jpeg", ImageFormatValidator.normalizeMimeType(null, "photo.jpg"))
        assertEquals("image/png", ImageFormatValidator.normalizeMimeType("image/png", "photo.png"))
        assertEquals("image/heic", ImageFormatValidator.normalizeMimeType(null, "image.heic"))
    }
}

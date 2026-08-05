package com.example.data.vault.image

import androidx.activity.result.contract.ActivityResultContracts

/**
 * Helper providing unified contract launcher definitions for Android Photo Picker and SAF fallback.
 * Allows ViewModels or UI components to trigger single or multi-select photo pickers without deprecated APIs.
 */
object ImagePickerContractHelper {

    /**
     * Standard modern Android Photo Picker contract for single image selection.
     */
    fun createSinglePhotoPickerRequest(): ActivityResultContracts.PickVisualMedia =
        ActivityResultContracts.PickVisualMedia()

    /**
     * Standard modern Android Photo Picker contract for multiple image selection.
     */
    fun createMultiplePhotoPickerRequest(maxItems: Int = 50): ActivityResultContracts.PickMultipleVisualMedia =
        ActivityResultContracts.PickMultipleVisualMedia(maxItems)

    /**
     * SAF fallback contract for older Android releases or alternative file pickers (GetContent).
     */
    fun createSafGetContentContract(): ActivityResultContracts.GetContent =
        ActivityResultContracts.GetContent()

    /**
     * Visual media type request specifier for image-only selection.
     */
    val imageOnlyVisualMediaRequest: ActivityResultContracts.PickVisualMedia.VisualMediaType =
        ActivityResultContracts.PickVisualMedia.ImageOnly
}

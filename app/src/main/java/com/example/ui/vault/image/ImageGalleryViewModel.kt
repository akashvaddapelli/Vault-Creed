package com.example.ui.vault.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.StorageError
import com.example.data.vault.image.ImageImportService
import com.example.data.vault.image.ImageImportServiceImpl
import com.example.data.vault.image.model.BatchImageImportProgress
import com.example.data.vault.image.model.ImportSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ImageGalleryState {
    object Loading : ImageGalleryState
    data class Success(
        val items: List<VaultItemPayload.Image>,
        val importProgress: BatchImageImportProgress? = null,
        val lastImportSummary: ImportSummary? = null
    ) : ImageGalleryState
    object Empty : ImageGalleryState
    data class Error(val message: String) : ImageGalleryState
}

/**
 * ViewModel for the Image Gallery & Secure Image Viewer.
 * Strictly complies with Session Security & Zero-Memory Wipe policies.
 */
class ImageGalleryViewModel(
    private val imageImportService: ImageImportService,
    private val storageRepository: StorageRepository,
    private val auditLogService: AuditLogService
) : ViewModel() {

    private val _galleryState = MutableStateFlow<ImageGalleryState>(ImageGalleryState.Loading)
    val galleryState: StateFlow<ImageGalleryState> = _galleryState.asStateFlow()

    private val _activeViewerItem = MutableStateFlow<VaultItemPayload.Image?>(null)
    val activeViewerItem: StateFlow<VaultItemPayload.Image?> = _activeViewerItem.asStateFlow()

    private val _viewerDecryptedBitmap = MutableStateFlow<Bitmap?>(null)
    val viewerDecryptedBitmap: StateFlow<Bitmap?> = _viewerDecryptedBitmap.asStateFlow()

    private val _viewerLoading = MutableStateFlow(false)
    val viewerLoading: StateFlow<Boolean> = _viewerLoading.asStateFlow()

    private val _viewerError = MutableStateFlow<String?>(null)
    val viewerError: StateFlow<String?> = _viewerError.asStateFlow()

    init {
        loadImages()
    }

    fun loadImages() {
        viewModelScope.launch {
            _galleryState.value = ImageGalleryState.Loading
            storageRepository.observeItemsByCategory(VaultCategoryType.IMAGES).collect { items ->
                val imagePayloads = items.map { baseItem ->
                    VaultItemPayload.Image(
                        metadata = baseItem,
                        mimeType = "image/jpeg"
                    )
                }
                if (imagePayloads.isEmpty()) {
                    _galleryState.value = ImageGalleryState.Empty
                } else {
                    _galleryState.value = ImageGalleryState.Success(items = imagePayloads)
                }
            }
        }
    }

    fun importImageUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val startTime = System.currentTimeMillis()

        viewModelScope.launch {
            imageImportService.batchImportImageUris(uris).collect { progress ->
                val currentItems = (_galleryState.value as? ImageGalleryState.Success)?.items ?: emptyList()
                var summary: ImportSummary? = null

                if (progress.isFinished) {
                    val duration = System.currentTimeMillis() - startTime
                    val totalSize = progress.importedItems.sumOf { it.sizeBytes }
                    val avgTime = if (progress.totalCount > 0) duration / progress.totalCount else 0L

                    summary = ImportSummary(
                        importedCount = progress.importedItems.size,
                        failedCount = progress.failedItems.size,
                        duplicateCount = progress.duplicatesCount,
                        corruptedCount = progress.failedItems.count { it.second is StorageError.CorruptedData },
                        cancelledCount = 0,
                        totalImportDurationMs = duration,
                        totalSizeBytesImported = totalSize,
                        averageImportTimeMs = avgTime
                    )
                }

                _galleryState.value = ImageGalleryState.Success(
                    items = currentItems,
                    importProgress = if (progress.isFinished) null else progress,
                    lastImportSummary = summary
                )
            }
        }
    }

    fun openImageViewer(item: VaultItemPayload.Image) {
        viewModelScope.launch {
            _activeViewerItem.value = item
            _viewerLoading.value = true
            _viewerError.value = null

            auditLogService.logEvent(
                eventType = AuditEventType.VIEW_SESSION_STARTED,
                description = "Started viewing session for image asset ID: ${item.metadata.id}",
                severity = AuditLogSeverity.INFO
            )
            auditLogService.logEvent(
                eventType = AuditEventType.IMAGE_VIEWED,
                description = "User requested decrypted viewing of ${item.metadata.displayName}",
                severity = AuditLogSeverity.INFO
            )

            withContext(Dispatchers.IO) {
                try {
                    val payloadResult = storageRepository.getItemRawBytes(item.metadata.id)
                    val rawBytes = payloadResult.getOrNull()

                    if (rawBytes == null) {
                        _viewerError.value = "Failed to decrypt image payload."
                        _viewerLoading.value = false
                        auditLogService.logEvent(
                            eventType = AuditEventType.CORRUPTED_IMAGE_DETECTED,
                            description = "Payload missing or corrupted for item ID: ${item.metadata.id}",
                            severity = AuditLogSeverity.ERROR
                        )
                        return@withContext
                    }

                    val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)

                    // Zero out raw byte array immediately after decoding
                    rawBytes.fill(0)

                    if (bitmap == null) {
                        _viewerError.value = "Image file is malformed or unreadable."
                        _viewerLoading.value = false
                        auditLogService.logEvent(
                            eventType = AuditEventType.CORRUPTED_IMAGE_DETECTED,
                            description = "Bitmap decoding failed for item ID: ${item.metadata.id}",
                            severity = AuditLogSeverity.ERROR
                        )
                        return@withContext
                    }

                    _viewerDecryptedBitmap.value = bitmap
                    _viewerLoading.value = false
                } catch (e: Exception) {
                    _viewerError.value = "Error opening image: ${e.message}"
                    _viewerLoading.value = false
                }
            }
        }
    }

    fun closeImageViewer() {
        viewModelScope.launch {
            val item = _activeViewerItem.value
            if (item != null) {
                auditLogService.logEvent(
                    eventType = AuditEventType.IMAGE_CLOSED,
                    description = "Closed view session for image ${item.metadata.displayName}",
                    severity = AuditLogSeverity.INFO
                )
                auditLogService.logEvent(
                    eventType = AuditEventType.VIEW_SESSION_ENDED,
                    description = "Ended viewing session for image asset ID: ${item.metadata.id}",
                    severity = AuditLogSeverity.INFO
                )
            }
            purgeSessionMemory()
        }
    }

    fun navigateNext() {
        val currentItem = _activeViewerItem.value ?: return
        val items = (_galleryState.value as? ImageGalleryState.Success)?.items ?: return
        val currentIndex = items.indexOfFirst { it.metadata.id == currentItem.metadata.id }
        if (currentIndex != -1 && currentIndex < items.size - 1) {
            purgeSessionMemory()
            openImageViewer(items[currentIndex + 1])
        }
    }

    fun navigatePrevious() {
        val currentItem = _activeViewerItem.value ?: return
        val items = (_galleryState.value as? ImageGalleryState.Success)?.items ?: return
        val currentIndex = items.indexOfFirst { it.metadata.id == currentItem.metadata.id }
        if (currentIndex > 0) {
            purgeSessionMemory()
            openImageViewer(items[currentIndex - 1])
        }
    }

    fun purgeSessionMemory() {
        _viewerDecryptedBitmap.value?.let { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        _viewerDecryptedBitmap.value = null
        _activeViewerItem.value = null
        _viewerLoading.value = false
        _viewerError.value = null
    }

    override fun onCleared() {
        super.onCleared()
        purgeSessionMemory()
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val vaultDao = db.vaultDao()
            val auditDao = db.auditLogDao()

            val encryptionService: EncryptionService = EncryptionServiceImpl()
            val storageService: StorageService = StorageServiceImpl(context.applicationContext)
            val metadataService: MetadataService = MetadataServiceImpl(vaultDao)
            val integrityService: IntegrityService = IntegrityServiceImpl(storageService, metadataService)
            val trashService: TrashService = TrashServiceImpl(vaultDao, metadataService, storageService)
            val auditLogService: AuditLogService = AuditLogServiceImpl(auditDao)

            val imageImportService: ImageImportService = ImageImportServiceImpl(
                context = context.applicationContext,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                integrityService = integrityService,
                vaultDao = vaultDao,
                auditLogService = auditLogService
            )

            val storageRepository: StorageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService,
                auditLogService = auditLogService
            )

            return ImageGalleryViewModel(
                imageImportService = imageImportService,
                storageRepository = storageRepository,
                auditLogService = auditLogService
            ) as T
        }
    }
}

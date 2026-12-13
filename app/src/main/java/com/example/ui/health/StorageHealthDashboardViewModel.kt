package com.example.ui.health

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.contract.StorageStatisticsService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.impl.StorageHealthServiceImpl
import com.example.data.storage.impl.StorageStatisticsServiceImpl
import com.example.data.storage.model.StorageHealthMetrics
import com.example.data.storage.model.VaultStorageStatistics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class DiagnosticReport(
    val orphanedFileCount: Int = 0,
    val missingPayloadCount: Int = 0,
    val orphanedFiles: List<File> = emptyList(),
    val missingPayloadIds: List<String> = emptyList()
)

class StorageHealthDashboardViewModel(
    private val context: Context,
    private val storageHealthService: StorageHealthService,
    private val storageStatisticsService: StorageStatisticsService
) : ViewModel() {

    private val _healthMetrics = MutableStateFlow<StorageHealthMetrics?>(null)
    val healthMetrics = _healthMetrics.asStateFlow()

    private val _vaultStatistics = MutableStateFlow<VaultStorageStatistics?>(null)
    val vaultStatistics = _vaultStatistics.asStateFlow()

    private val _diagnosticReport = MutableStateFlow(DiagnosticReport())
    val diagnosticReport = _diagnosticReport.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking = _isChecking.asStateFlow()

    private val _isRepairing = MutableStateFlow(false)
    val isRepairing = _isRepairing.asStateFlow()

    init {
        loadHealthAndStats()
    }

    fun loadHealthAndStats() {
        viewModelScope.launch(Dispatchers.IO) {
            _isChecking.value = true
            try {
                storageHealthService.getStorageHealthMetrics().onSuccess {
                    _healthMetrics.value = it
                }
                storageStatisticsService.getVaultStatistics().onSuccess {
                    _vaultStatistics.value = it
                }
                runDiagnosticsInternal()
            } catch (_: Exception) {
            } finally {
                _isChecking.value = false
            }
        }
    }

    private suspend fun runDiagnosticsInternal() {
        val db = VaultDatabase.getInstance(context)
        val allItems = db.vaultDao().getAllItemsSync()
        val dbIds = allItems.map { it.id }.toSet()

        val vaultRoot = File(context.filesDir, "vault")
        val diskFiles = mutableListOf<File>()
        
        val subdirs = listOf("images", "videos", "documents", "passwords", "notes", "emails", "trash", "quarantine", "temp")
        subdirs.forEach { sub ->
            val dir = File(vaultRoot, sub)
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.filter { it.isFile && it.name.endsWith(".enc") }?.let {
                    diskFiles.addAll(it)
                }
            }
        }

        // 1. Orphans: file exists on disk but has NO DB record
        val orphanedList = diskFiles.filter { file ->
            val id = file.nameWithoutExtension
            !dbIds.contains(id)
        }

        // 2. Missing: DB record exists but file NOT on disk
        val missingList = mutableListOf<String>()
        allItems.forEach { item ->
            val itemId = item.id
            val fileExists = subdirs.any { sub ->
                File(File(vaultRoot, sub), "$itemId.enc").exists()
            }
            if (!fileExists) {
                missingList.add(itemId)
            }
        }

        _diagnosticReport.value = DiagnosticReport(
            orphanedFileCount = orphanedList.size,
            missingPayloadCount = missingList.size,
            orphanedFiles = orphanedList,
            missingPayloadIds = missingList
        )
    }

    fun repairVault() {
        _isRepairing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val report = _diagnosticReport.value
                val db = VaultDatabase.getInstance(context)

                // 1. Delete orphaned files from disk
                report.orphanedFiles.forEach { file ->
                    if (file.exists()) {
                        file.delete()
                    }
                }

                // 2. Delete missing payload indices from DB so UI doesn't crash or display empty items
                report.missingPayloadIds.forEach { id ->
                    db.vaultDao().deleteItemById(id)
                }

                // Refresh everything
                loadHealthAndStats()
            } catch (_: Exception) {
            } finally {
                _isRepairing.value = false
            }
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val appContext = context.applicationContext
            val liveVaultDao = VaultDatabase.liveVaultDao(appContext)
            val healthService = StorageHealthServiceImpl(appContext, liveVaultDao)
            val statisticsService = StorageStatisticsServiceImpl(liveVaultDao, appContext)

            return StorageHealthDashboardViewModel(
                context = appContext,
                storageHealthService = healthService,
                storageStatisticsService = statisticsService
            ) as T
        }
    }
}
